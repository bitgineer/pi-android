pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven {
            url = uri("https://jitpack.io")
            content {
                includeGroup("com.github.termux.termux-app")
            }
        }
    }
}

rootProject.name = "pi-android"

// Pure Kotlin/JVM protocol core. Deliberately an Android-free module so the
// RPC framing, command builders, event parsing and transcript projection can be
// unit-tested with nothing but a JDK (see docs/pi-android-app-design.md §7.1).
include(":protocol")

// Shared foundation: structured concurrency, localization, provider form models,
// session tree/list models, and project layout config. Zero dependency on UI/runtime/bridge.
include(":core:common")

// Standalone design system: OKHSL/OKLab PiTheme, PiPalette, PiMotion springs,
// Lucide PiIcons, PiTextField (TextFieldState), PiDialog/PiSheet, PiWindowClass,
// PiSkeleton, PiChoreography, and bundled typography fonts.
include(":core:designsystem")

// The Android application: Compose UI, runtime provisioning, device bridge.
include(":app")

// Macrobenchmark harness (com.android.test, targetProjectPath = ":app"): cold-start
// StartupTimingMetric & FrameTimingMetric.
include(":benchmark")
