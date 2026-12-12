# ProGuard rules for KeyFlux module
-keepattributes SourceFile,LineNumberTable
-dontwarn kotlin.jvm.internal.SourceDebugExtension

# Xposed entry point(s): every IXposedHookLoadPackage implementor must survive.
# Each instance is found reflectively by name via the assets/xposed_init file.
-keep public class com.keyflux.PluginEntry { *; }
-keep public class * implements de.robv.android.xposed.IXposedHookLoadPackage { *; }

# Methods hooked by reflection (names must not be obfuscated).
-keepclassmembers class * {
    public static ** Companion;
}

# Keep R8 from stripping members accessed via XposedHelpers reflection.
-keepclassmembers class * {
    *** getPreferenceScreen();
    *** findPreference(java.lang.String);
    *** addPreference(androidx.preference.Preference);
}
