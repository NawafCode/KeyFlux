# ProGuard rules for KeyFlux (libxposed API 102)
-keepattributes SourceFile,LineNumberTable
-dontwarn kotlin.jvm.internal.SourceDebugExtension
-dontwarn io.github.libxposed.annotation.**
-adaptresourcefilecontents META-INF/xposed/java_init.list

# Single XposedModule entry class required for API 102 hot reload.
-keep,allowoptimization public class com.keyflux.PluginEntry {
    public <init>();
}
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}

# Preserved for cross-classloader hot-reload unwrapping in TextMacroHooker.
-keep class com.keyflux.hooks.gboard.TextMacroHooker$KeyFluxInputConnection {
    public android.view.inputmethod.InputConnection unwrapKeyFluxTarget();
}
# The API 33+ subclass must keep the suffix that unwrapIfPreviousGeneration matches.
-keepnames class * extends com.keyflux.hooks.gboard.TextMacroHooker$KeyFluxInputConnection
