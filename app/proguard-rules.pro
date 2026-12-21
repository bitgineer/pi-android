# Pi for Android R8 / ProGuard rules

# Keep crash stack traces readable (for PiCrashStore & DiagnosticsReport)
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,AnnotationDefault
-renamesourcefileattribute SourceFile

# Android entry points (also kept by AAPT2, reinforced explicitly)
-keep class app.pi.PiApplication { *; }
-keep class app.pi.MainActivity { *; }
-keep class app.pi.service.PiEngineService { *; }

# Navigation 3 NavKey routes & kotlinx.serialization reflective serializers
# rememberNavBackStack() uses NavKeySerializer (Class.forName + kotlinx.serialization.serializer)
# which crashes immediately in R8 Release builds if NavKey subclasses, Companion, INSTANCE,
# serializer(), or $$serializer are obfuscated or stripped.
-keep class kotlin.Metadata { *; }
-keep interface androidx.navigation3.runtime.NavKey { *; }
-keep class * implements androidx.navigation3.runtime.NavKey { *; }
-keep interface app.pi.ui.navigation.** { *; }
-keep class app.pi.ui.navigation.** { *; }

-keep,includedescriptorclasses class kotlinx.serialization.** { *; }
-keep class * implements kotlinx.serialization.KSerializer { *; }
-keep @kotlinx.serialization.Serializable class * { *; }
-keepclassmembers @kotlinx.serialization.Serializable class * {
    static *** Companion;
    static *** INSTANCE;
    *** serializer(...);
    <init>(...);
}
-keepclassmembers class **$Companion {
    *** serializer(...);
}
-keep class **$$serializer { *; }

# Jetpack ViewModel / AndroidViewModel reflective constructors
# (PiSessionViewModel and Nav3 route-scoped ViewModels instantiated via viewModel())
-keep class * extends androidx.lifecycle.AndroidViewModel {
    public <init>(android.app.Application);
}
-keep class * extends androidx.lifecycle.ViewModel {
    public <init>();
}

# Keep @androidx.annotation.Keep classes & members explicitly
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}

# Termux native terminal-emulator JNI (libtermux.so) & terminal-view
-keep class com.termux.terminal.** { *; }
-keep class com.termux.view.** { *; }
-dontwarn com.termux.terminal.**
-dontwarn com.termux.view.**

# Shizuku Binder / AIDL / ContentProvider / UserService
-keep class app.pi.bridge.DeviceShizukuUserService {
    public <init>();
    *;
}
-keep class app.pi.bridge.IShizukuExecService** { *; }
-keep class * implements android.os.IInterface { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**

# AndroidSVG (CSS/SAX reflection & parser)
-keep class com.caverock.androidsvg.** { *; }
-dontwarn com.caverock.androidsvg.**

# SnakeYAML & Jsoup
-keep class org.yaml.snakeyaml.** { *; }
-dontwarn org.yaml.snakeyaml.**
-dontwarn org.jsoup.**

# kotlinx.serialization / coroutines runtime safety
-dontwarn kotlinx.serialization.**
-dontwarn kotlinx.coroutines.**
-dontwarn org.jetbrains.markdown.**
