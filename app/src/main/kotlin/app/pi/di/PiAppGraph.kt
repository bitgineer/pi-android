package app.pi.di

import android.app.Application
import app.pi.domain.AutocompleteRepository
import app.pi.domain.EngineRuntimeRepository
import app.pi.domain.ExtensionRenderRepository
import app.pi.domain.ExtensionUiRepository
import app.pi.domain.NavigationOverlayRepository
import app.pi.domain.SessionLibraryRepository
import app.pi.domain.SettingsRepository
import app.pi.domain.WorkspaceRepository
import app.pi.engine.PiEngineHost
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.DependencyGraph
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.createGraphFactory

/**
 * Compile-time verified Metro DI dependency graph for Pi Android (`AppScope`).
 *
 * Replaces the hand-written `PiAppContainer` service locator with a compiler-checked
 * FIR/IR dependency graph (zero KSP overhead, zero reflection). Every `@SingleIn(AppScope::class)`
 * binding is lazily initialized on first access so cold startup stays unaffected.
 */
@DependencyGraph(AppScope::class)
interface PiAppGraph {

    val app: Application
    val engineHost: PiEngineHost
    val engineRuntime: EngineRuntimeRepository
    val extensionUi: ExtensionUiRepository
    val navigationOverlay: NavigationOverlayRepository
    val settings: SettingsRepository
    val workspaces: WorkspaceRepository
    val sessionLibrary: SessionLibraryRepository
    val extensionRender: ExtensionRenderRepository
    val autocomplete: AutocompleteRepository

    @SingleIn(AppScope::class)
    @Provides
    fun provideEngineHost(app: Application): PiEngineHost = PiEngineHost(app)

    @SingleIn(AppScope::class)
    @Provides
    fun provideEngineRuntime(engineHost: PiEngineHost): EngineRuntimeRepository =
        EngineRuntimeRepository(engineHost)

    @SingleIn(AppScope::class)
    @Provides
    fun provideExtensionUi(): ExtensionUiRepository = ExtensionUiRepository()

    @SingleIn(AppScope::class)
    @Provides
    fun provideNavigationOverlay(): NavigationOverlayRepository = NavigationOverlayRepository()

    @SingleIn(AppScope::class)
    @Provides
    fun provideSettings(app: Application): SettingsRepository = SettingsRepository(app)

    @SingleIn(AppScope::class)
    @Provides
    fun provideWorkspaces(app: Application): WorkspaceRepository = WorkspaceRepository(app)

    @SingleIn(AppScope::class)
    @Provides
    fun provideSessionLibrary(
        app: Application,
        engineHost: PiEngineHost,
    ): SessionLibraryRepository = SessionLibraryRepository(app, engineHost)

    @SingleIn(AppScope::class)
    @Provides
    fun provideExtensionRender(): ExtensionRenderRepository = ExtensionRenderRepository()

    @SingleIn(AppScope::class)
    @Provides
    fun provideAutocomplete(app: Application): AutocompleteRepository = AutocompleteRepository(app)

    @DependencyGraph.Factory
    interface Factory {
        fun create(@Provides app: Application): PiAppGraph
    }

    companion object {
        fun create(app: Application): PiAppGraph = createGraphFactory<Factory>().create(app)
    }
}
