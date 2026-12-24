import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.metro)
}

android {
    namespace = "app.pi"
    // AGP 9 structured compileSdk DSL targeting Android 17 minor release 37.1
    // (required by Jetpack Compose 1.13.1 / BOM 2026.12.00).
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    // ---------------------------------------------------------------------
    // targetSdk is a *runtime capability switch*, not a style choice.
    //
    // Android 10 (API 29) stopped letting an app execve() files in its own data
    // directory. pi's whole runtime lives there (the Ubuntu rootfs, Node, every
    // tool), so the choice is:
    //
    //   28  the pre-W^X sandbox. Termux pins 28 for exactly this reason, and the
    //       local DSH app on this device ships proot via jniLibs + PROOT_LOADER
    //       which is only necessary at >= 29. Known good. Play-incompatible.
    //   36  Play-viable: proot's loader is exec'd from nativeLibraryDir and maps
    //       the guest binaries itself. Reported working on API 35/36, but not
    //       proven on this device yet.
    //
    // Default is 28 so a sideloaded build is known-good; CI also produces the
    // 36 variant (`-Ppi.targetSdk=36`) so the modern path can be validated on
    // hardware instead of guessed at.
    // ---------------------------------------------------------------------
    val piTargetSdk = (project.findProperty("pi.targetSdk") as String?)?.toInt() ?: 28

    defaultConfig {
        applicationId = "app.pi"
        minSdk = 26
        targetSdk = piTargetSdk
        versionCode = 30
        versionName = "0.6.0"

        // The bundled runtime is aarch64-only: proot loader, glibc rootfs, Node.
        // One ABI, no `splits`: the APK carries hundreds of prebuilt binaries and
        // shipping a second ABI would double the payload for no user.
        ndk { abiFilters += "arm64-v8a" }
    }

    /**
     * A committed sideload key, on purpose.
     *
     * CI's generated debug keystore differs on every run, so every build would
     * carry a different signature and refuse to install over the previous one —
     * the user would have to uninstall first, every single time. With a fixed key
     * the app upgrades in place.
     *
     * The trade-off is real and deliberate: the key is in the repo, so anyone who
     * can write to the repo can sign an update. That is acceptable for a personal
     * sideload build and **not** acceptable for anything distributed through a
     * store — those must set `PI_KEYSTORE` properties instead (see below).
     */
    signingConfigs {
        create("sideload") {
            // An out-of-band distribution key wins if supplied; otherwise the
            // committed sideload key.
            val external = System.getenv("PI_KEYSTORE")
            storeFile = if (external != null) file(external) else rootProject.file("keystore/pi-sideload.jks")
            storePassword = System.getenv("PI_KEYSTORE_PASSWORD") ?: "android"
            keyAlias = System.getenv("PI_KEY_ALIAS") ?: "pi"
            keyPassword = System.getenv("PI_KEY_PASSWORD") ?: "android"
        }
    }

    buildTypes {
        // Side-by-side dev variant: debug builds install as app.pi.dev labelled
        // "Pi Dev" (label via src/debug/res/values*/strings.xml app_name override;
        // the manifest uses @string/app_name) so they can be installed next to the
        // release app.pi without overwriting it.
        // On THIS branch (fix/spinner-30fps-leaf) release is ALSO the dev test
        // variant: release below carries applicationIdSuffix = ".dev" too, so the
        // CI release APK (R8/minified like stock app.pi) installs side-by-side as
        // app.pi.dev / "Pi Dev" (label via src/release/res/values*/strings.xml).
        // Debug builds crash upstream (VerifyError); release is the testable path.
        debug {
            applicationIdSuffix = ".dev"
        }
        release {
            applicationIdSuffix = ".dev"
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            val hasKey = System.getenv("PI_KEYSTORE") != null ||
                rootProject.file("keystore/pi-sideload.jks").exists()
            signingConfig =
                if (hasKey) signingConfigs.getByName("sideload") else signingConfigs.getByName("debug")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    // ---------------------------------------------------------------------
    // The runtime payload assets must be *stored*, not deflated — and their file
    // names must not end in `.gz`.
    //
    // ## Why the names matter (this was a total boot failure)
    //
    // The Android Gradle Plugin gunzips an asset whose file *extension* is `gz`
    // while it merges assets, and renames it at the same time:
    // `com.android.ide.common.resources.AssetItem` tests
    // `Files.getFileExtension(name).toLowerCase(Locale.US).equals("gz")` and then
    // applies `Files.getNameWithoutExtension`, which removes only the final `.gz`.
    // So the assembler wrote `assets/runtime/ubuntu-base.tar.gz` and the APK
    // contained `ubuntu-base.tar`: 106 MB of uncompressed tar instead of the
    // 28.5 MiB source file, under a name nothing asked for. `RuntimeProvisioner`
    // looks up `runtime/ubuntu-base.tar.gz`, `AssetManager.open()` answered with a
    // bare-path FileNotFoundException, and the runtime never provisioned — on
    // every build, from the first one:
    //
    //   packaged asset unreadable: runtime/ubuntu-base.tar.gz
    //   assets/runtime/ contains: fd.tar, node.tar, pi-engine.tar, ripgrep.tar, ubuntu-base.tar
    //
    // It is NOT aapt2: aapt2 2.20-14304508, run against a directory laid out like
    // this one, ships `ubuntu-base.tar.gz` and `pi-engine.tgz` under their own
    // names. The merge step runs first, so no flag on the aapt2 command line can
    // undo it — only the name can.
    //
    // The payloads are therefore named with `PAYLOAD_SUFFIX = ".tgz"` in
    // tools/fetch-runtime.mjs — the same gzip bytes, under an extension AGP leaves
    // alone (`Files.getFileExtension("ubuntu-base.tgz")` is `tgz`).
    // **Renaming any of them back to `.gz` re-breaks the app**, silently and with
    // a *smaller* APK as the only symptom.
    //
    // ## Why they must be stored
    //
    // A stored asset is served straight out of the APK's bytes, and it is also the
    // only kind `AssetManager.openFd()` can hand back a file descriptor for;
    // RuntimeProvisioner's reader has three layers (open/STREAMING, open/BUFFER,
    // openFd) and the third is only real because of this block.
    //
    // The list has to name the *actual* suffix: with `"gz"` listed and the files
    // named `.tgz`, none of the six payloads matched, every one of them was
    // deflated, and the `openFd()` layer went dead. `tgz` covers all six today.
    // `xz` and `tar` are kept so a future repack (the assembler already
    // re-compresses Node from `.tar.xz`) cannot quietly reintroduce a compressed
    // payload.
    //
    // AGP 8.13.2 DSL, checked against the artifacts and *compiled* against them
    // rather than recalled:
    //   * the block is `androidResources { }` — CommonExtension declares both
    //     `getAndroidResources()` and `androidResources(Function1)` in
    //     gradle-api-8.13.2.jar, and its receiver is ApplicationAndroidResources.
    //   * inside it the canonical spelling is the *property*:
    //         noCompress += listOf("tgz", "xz", "tar")
    //     `noCompress(String)` / `noCompress(String...)` still resolve but carry
    //     @Deprecated("Replaced with property noCompress"). Kotlin types the getter
    //     as the platform type (Mutable)Collection<String>!, so `+=` binds to
    //     MutableCollection.plusAssign — verified by compiling both spellings
    //     against the real jar with this project's Kotlin 2.2.21: the property
    //     form is clean, the method form emits the deprecation warning.
    //   * it is additive either way (AaptOptions calls Collections.addAll on the
    //     internal list), so AAPT2's own default no-compress extensions (.png,
    //     .jpg, …) are left in place.
    //   * AGP turns these entries into AAPT2's `--no-compress-regex`, a
    //     suffix-anchored, case-insensitive alternation — the `tgz` entry becomes
    //     the group `(t|T)(g|G)(z|Z)$` (PackagingUtils.getNoCompressForAapt ->
    //     AaptV2CommandBuilder.getNoCompressRegex). Matching on a suffix is why no
    //     leading dot is needed.
    //
    // This does NOT touch jniLibs. `packaging.jniLibs.useLegacyPackaging` is a
    // separate switch: it becomes
    // PackagingUtils.getNativeLibrariesLibrariesPackagingMode(Boolean) ->
    // NativeLibrariesPackagingMode, while `androidResources.noCompress` only
    // reaches AAPT2's *asset* compression. The four lib*.so files are packaged by
    // the `packaging {}` block below, unchanged.
    //
    // Storing the payloads makes the APK a little larger and the first launch a
    // little slower (nothing to inflate, but nothing compressed either). That is
    // the price of being able to open them at all.
    // ---------------------------------------------------------------------
    androidResources {
        // `ttf`: the bundled text faces (`res/font/` — the reading serif pair and JetBrains
        // Mono, ~6.7 MB). A stored font is `mmap`ped by the platform, so only the glyph pages
        // actually drawn become resident; a deflated one is inflated into memory in full first.
        noCompress += listOf("tgz", "xz", "tar", "ttf")
        localeFilters += listOf("en", "zh-rCN")
    }

    packaging {
        // Executables disguised as lib*.so must be written to disk, not mmapped
        // from the APK: Android 10+ refuses execve() on app_data_file, and
        // nativeLibraryDir is the one writable-by-us location that is executable.
        jniLibs { useLegacyPackaging = true }
        resources.excludes += setOf(
            "META-INF/AL2.0",
            "META-INF/LGPL2.1",
            "META-INF/*.kotlin_module",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
            "META-INF/DEPENDENCIES",
            "DebugProbesKt.bin",
        )
    }

    lint {
        abortOnError = false
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose_compiler_config.conf"))
}

/**
 * Generates a deterministic content-addressed manifest (`pi-media-v2/manifest.txt`) from
 * `src/main/assets/pi-media-v2/` at build time.
 *
 * Format:
 * ```
 * v1 <16-hex-sha256>
 * <sorted relative file path 1>
 * <sorted relative file path 2>
 * ...
 * ```
 *
 * Notice the filename has no leading dot: AAPT2 drops dotfiles by default during asset
 * packaging. At runtime, `BuiltinMediaStore` reads this single ~4 KB manifest to detect
 * changes automatically (no manual version stamps) and flat-extracts the exact file list
 * without recursive `AssetManager.list()` IPC calls.
 */
@CacheableTask
abstract class GenerateMediaManifestTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val mediaAssetsDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputAssetsDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val srcRoot = mediaAssetsDir.get().asFile
        val outDir = outputAssetsDir.get().asFile.resolve("pi-media-v2")
        outDir.mkdirs()

        val relFiles = if (srcRoot.isDirectory) {
            srcRoot.walkTopDown()
                .filter { file ->
                    file.isFile &&
                        file.name != "manifest.txt" &&
                        !file.name.startsWith(".")
                }
                .map { it.relativeTo(srcRoot).invariantSeparatorsPath }
                .sorted()
                .toList()
        } else {
            emptyList()
        }

        val sha = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        for (rel in relFiles) {
            sha.update(rel.toByteArray(Charsets.UTF_8))
            sha.update(0)
            srcRoot.resolve(rel).inputStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    sha.update(buf, 0, n)
                }
            }
            sha.update(0)
        }
        val digestHex = sha.digest().take(8).joinToString("") { "%02x".format(it) }
        val manifestText = buildString {
            append("v1 ")
            append(digestHex)
            append('\n')
            for (rel in relFiles) {
                append(rel)
                append('\n')
            }
        }
        outDir.resolve("manifest.txt").writeText(manifestText, Charsets.UTF_8)
    }
}

androidComponents {
    onVariants { variant ->
        val capName = variant.name.replaceFirstChar { it.uppercaseChar() }
        val taskProvider = tasks.register<GenerateMediaManifestTask>("generate${capName}MediaManifest") {
            mediaAssetsDir.set(layout.projectDirectory.dir("src/main/assets/pi-media-v2"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(
            taskProvider,
            GenerateMediaManifestTask::outputAssetsDir,
        )
    }
}

dependencies {
    implementation(project(":protocol"))
    implementation(project(":core:common"))
    implementation(project(":core:designsystem"))

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.runtime.retain)
    debugImplementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.icons.lucide)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    implementation(libs.core.ktx)
    implementation(libs.core.splashscreen)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.lifecycle.viewmodel.navigation3)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.webkit)
    implementation(libs.exifinterface)
    implementation(libs.kotlinx.coroutines.core)

    // Installs src/main/baseline-prof.txt (packaged as assets/dexopt/baseline.prof) on
    // first launch, so ART AOT-compiles the cold-start path instead of interpreting it.
    implementation(libs.profileinstaller)
    implementation(libs.jetbrains.markdown)

    // Rich rendering: SVG (Mermaid/MathJax output), safe HTML, safe YAML.
    implementation(libs.androidsvg)
    implementation(libs.jsoup)
    implementation(libs.snakeyaml)

    // Native terminal engine (Termux terminal-emulator + terminal-view): real kernel
    // forkpty / TIOCSWINSZ / SIGWINCH via libtermux.so + 60fps native Canvas renderer.
    implementation(libs.termux.terminal.emulator)
    implementation(libs.termux.terminal.view)

    // Native Android media editing, playback & inspection (Media3 1.11.1).
    implementation(libs.media3.transformer)
    implementation(libs.media3.effect)
    implementation(libs.media3.common)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.inspector)
    implementation(libs.media3.inspector.frame)

    // Elevated (uid=2000 / root) shell via official Shizuku UserService (AIDL)
    // and ShizukuProvider (auto-initializes Sui as well). MIT, no native code.
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
}
