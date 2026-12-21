package app.pi

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import app.pi.bridge.BrowserFileChooserBridge
import androidx.core.content.IntentCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import app.pi.i18n.LocalPiResources
import app.pi.i18n.PiLocale
import app.pi.ui.PiMemoryTrimmer
import app.pi.ui.PiRoot
import app.pi.ui.PiSessionViewModel
import app.pi.ui.render.PiRichBlockHeightCache
import app.pi.ui.render.RowHeightCache
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.PiUiScale
import app.pi.ui.theme.ProvidePiBaseScaleSource
import app.pi.ui.theme.ProvidePiUiScale

class MainActivity : ComponentActivity() {

    private val browserFileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        BrowserFileChooserBridge.onActivityResult(result.resultCode, result.data)
    }

    override fun onStart() {
        super.onStart()
        ViewModelProvider(this)[PiSessionViewModel::class.java].onAppForegrounded()
    }

    override fun onDestroy() {
        BrowserFileChooserBridge.unregisterLauncher()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        PiMemoryTrimmer.onTrimMemory(level)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val session = ViewModelProvider(this)[PiSessionViewModel::class.java]
        dispatchShareIntent(intent, session)
    }

    private fun dispatchShareIntent(intent: Intent?, session: PiSessionViewModel) {
        if (intent == null) return
        val action = intent.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return

        val uris = LinkedHashSet<Uri>()
        if (action == Intent.ACTION_SEND) {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { uris.add(it) }
        } else {
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?.forEach { if (it != null) uris.add(it) }
        }
        // ClipData fallback (modern Android shares often place URIs in ClipData).
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        }
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
        val extraText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        val combinedText = when {
            subject.isNotEmpty() && extraText.isNotEmpty() && !extraText.contains(subject) -> "$subject\n$extraText"
            extraText.isNotEmpty() -> extraText
            subject.isNotEmpty() -> subject
            else -> null
        }

        if (combinedText != null || uris.isNotEmpty()) {
            session.enqueueIncomingShare(combinedText, uris.toList())
        }
        // Clear action so configuration changes or relaunch from recents never replay this share.
        intent.action = Intent.ACTION_MAIN
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        BrowserFileChooserBridge.registerLauncher { chooserIntent ->
            runCatching {
                browserFileChooserLauncher.launch(chooserIntent)
                true
            }.getOrDefault(false)
        }

        // 在 Compose 首次组合前即触发引擎冷启动（`boot()` 有幂等守卫，PiRoot 重复调用为零开销），
        // 让引擎进程拉起与首帧 UI 布局完全并行。
        val session = ViewModelProvider(this)[PiSessionViewModel::class.java]
        session.boot()
        if (savedInstanceState == null) {
            dispatchShareIntent(intent, session)
        }

        setContent {
            // isSystemInDarkTheme() is @Composable, so it has to be read in the
            // composition. It is only an input to the theme resolution: pi's
            // `theme` setting may name one theme ("dark", "my-theme") or the
            // automatic pair "lightTheme/darkTheme", and the pair is resolved
            // against this value — the same job `resolveThemeSetting` does for
            // pi's own terminal background detection (`theme.ts:597-608`).
            val systemDark = isSystemInDarkTheme()
            val theme by session.theme.collectAsStateWithLifecycle()
            // 仅订阅 typographyProfile：避免流式输出每 token / 1Hz 工具计时都触发整个 MainActivity 根重组。
            val typographyProfile by remember(session) {
                session.state.map { it.prefs.typographyProfile }.distinctUntilChanged()
            }.collectAsStateWithLifecycle(initialValue = session.state.value.prefs.typographyProfile)

            LaunchedEffect(systemDark) { session.startUiPreferences(systemDark) }

            // The system bars must follow **pi's** theme, not the platform's.
            //
            // `enableEdgeToEdge()` on its own decides both bars from the *system*
            // night mode, and for the navigation bar it paints AndroidX's own
            // scrim: `SystemBarStyle.auto(DefaultLightScrim, DefaultDarkScrim)`,
            // where the light scrim is `0xe6FFFFFF` — 90 % white. This app's
            // colours do not come from the system, they come from pi's theme
            // setting (`PiPalette.kt`), so a phone in light mode showing a dark
            // pi theme got a white navigation bar under a black app: the bar read
            // as a separate white strip, which is exactly what the user reported
            // ("黑白对撞了都… 现在为什么底部是白条"). The status bar has the same
            // problem in the other direction: its *icons* were chosen from the
            // system mode, so light mode would have drawn dark icons on this
            // app's dark top bar.
            //
            // Re-applying both styles with `detectDarkMode` reading the resolved
            // pi theme corrects the source of truth for the **icon polarity** and
            // for the API 28-and-below scrim colours. On API 29+ `auto` ignores
            // those colours (it returns transparent), but re-enables the
            // platform's contrast enforcement — see the explicit switch below.
            // The status bar keeps transparent/transparent because the app draws
            // its own page colour edge-to-edge behind it.
            LaunchedEffect(theme.dark) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) {
                        theme.dark
                    },
                    navigationBarStyle = SystemBarStyle.auto(NAV_LIGHT_SCRIM, NAV_DARK_SCRIM) {
                        theme.dark
                    },
                )
                // `SystemBarStyle.auto` has `nightMode == MODE_NIGHT_AUTO`, and on
                // API 29+ AndroidX turns the platform's navigation-bar contrast
                // enforcement back **on** for that branch (`EdgeToEdge.kt`:
                // `isNavigationBarContrastEnforced = nightMode == MODE_NIGHT_AUTO`).
                // That overrides the XML theme's
                // `android:enforceNavigationBarContrast=false`, and the platform
                // then paints its own ~90 % white scrim over the bar: with this
                // app's near-white page it read as a separate colour strip, and
                // anything scrolled under the bar was washed out (user report
                // 2026-10-26, "输入框和导航条之间有个色条"). In dark mode the
                // platform scrim is `#801B1B1B` on `#21252C` and is invisible,
                // which is why the strip only showed in light mode.
                //
                // The bar is meant to be genuinely transparent — the app draws the
                // page colour edge-to-edge behind it — so switch the enforcement
                // off after every re-application of the styles.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    window.isNavigationBarContrastEnforced = false
                }
            }

            // The palette is the resolved pi theme, not two hand-written
            // constants: a theme file the user tuned on their desktop changes
            // this app as well, which is the stated intent of `PiPalette.kt`.
            //
            // The window's own ground is re-pointed at that palette's page colour
            // here. `res/values/colors.xml` (day) and `res/values-night/colors.xml`
            // (night) can only carry the *system* polarity's page, because at the
            // moment the starting window is drawn nothing has read pi's `theme`
            // setting yet. Once it has been resolved, a pi theme pinned to the
            // opposite polarity would otherwise leave the window ground on the
            // wrong side of the hand-over for every later frame the system draws
            // (a resize, an activity recreate). The colour is opaque, so this
            // cannot leak a previous frame through.
            LaunchedEffect(theme.palette.pageBg) {
                window.setBackgroundDrawable(ColorDrawable(theme.palette.pageBg.toArgb()))
            }

            val activeLanguage = PiLocale.language
            val localizedResources = remember(activeLanguage, PiLocale.isZh) {
                PiLocale.localizedResources(this@MainActivity, activeLanguage)
            }
            val uiScalePercent = PiUiScale.scalePercent
            var initialScaleObserved by remember { mutableStateOf(false) }
            LaunchedEffect(uiScalePercent) {
                if (initialScaleObserved) {
                    RowHeightCache.shared.clear()
                    PiRichBlockHeightCache.clear()
                } else {
                    initialScaleObserved = true
                }
            }

            ProvidePiBaseScaleSource {
                ProvidePiUiScale(uiScalePercent) {
                    CompositionLocalProvider(LocalPiResources provides localizedResources) {
                        PiTheme(
                            dark = theme.dark,
                            palette = theme.palette,
                            // `app.appearance.typography` / `.lineHeight` / `.fontSize`, resolved
                            // once in `readPrefs`. It replaced the bare `fontScaleDelta`: the same
                            // offset is inside the profile, together with the preset's sizes, gaps,
                            // headings and radii.
                            typographyProfile = typographyProfile,
                        ) {
                            PiRoot()
                        }
                    }
                }
            }
        }
    }
}

/**
 * AndroidX's own navigation-bar scrim values (`EdgeToEdge.kt`'s
 * `DefaultLightScrim`/`DefaultDarkScrim`), repeated here because re-applying the
 * styles with our own `detectDarkMode` means supplying both scrims ourselves.
 *
 * They only reach the window on API 28 and below: on API 29+ `SystemBarStyle.auto`
 * returns transparent and relies on the platform's contrast enforcement instead —
 * which `LaunchedEffect(theme.dark)` turns back **off**, so the bar there is
 * genuinely transparent and the page colour shows through. On the older 3-button
 * devices these are the translucent fallback `enableEdgeToEdge()` would have used.
 */
private val NAV_LIGHT_SCRIM = Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
private val NAV_DARK_SCRIM = Color.argb(0x80, 0x1b, 0x1b, 0x1b)
