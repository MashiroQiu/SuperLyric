# Preserve source file names and line numbers for diagnostics
-keepattributes SourceFile,LineNumberTable

# Gson uses generic signatures for deserialization
-keepattributes Signature

# Xposed module entry loaded via java_init.list.
# Keep the entire Xposed-only entry / loader boundary isolated from R8 horizontal class merging:
# io.github.libxposed.api.* is compileOnly (present in LSPosed hook processes, absent in the
# normal app UI / XposedProvider process). If R8 merges Xposed-only classes or lambdas into
# app-process classes (e.g. androidx.lifecycle / Compose / Miuix), ART throws NoClassDefFoundError
# when resolving ModuleEntrance / XposedModule during app startup.
-keep class com.hchen.superlyricx.HookEntrance { *; }
-keep class com.hchen.hooktool.entry.** { *; }
-keep class * extends com.hchen.hooktool.entry.ModuleEntrance { *; }
-keep class com.hchen.superlyricx.plugin.app.** { *; }
-keep class com.hchen.superlyricx.service.core.SuperLyricSystemService { *; }

# The framework calls into this hook from system_server. Keep its API-only types
# isolated from the regular app and the plugin host during class merging.
-keep class com.hchen.superlyricx.service.core.ReloadEndpoints { *; }
-keep class com.hchen.superlyricx.service.core.ReloadEndpoints$* { *; }
-keep class * implements io.github.libxposed.api.XposedInterface$Hooker { *; }

# Keep miuix-nav @Serializable route hierarchy and generated serializers
-keep class com.hchen.superlyricx.ui.navigation.** { *; }

# SuperLyricApi 3.x & 4.0 Binder/Parcelable models
-keep class com.hchen.superlyricapi.** { *; }

# Stable Plugin SDK contract, unified HookTool 4.0 toolchain & lazy DexKit API exposed to .slxp plugins
-keep class com.hchen.superlyricx.plugin.api.** { *; }
-keep class org.luckypray.dexkit.** { *; }
-keep class com.hchen.hooktool.kt.** { *; }
-keep class com.hchen.hooktool.hook.** { *; }
-keep class com.hchen.hooktool.reflect.** { *; }
-keep class com.hchen.hooktool.host.** { *; }
-keep class com.hchen.hooktool.config.** { *; }
-keep class com.hchen.hooktool.log.** { *; }
-keep class kotlin.** { *; }
-keep class kotlinx.** { *; }
-keep class androidx.annotation.** { *; }

# Keep Gson DTOs in network module
-keepclassmembers class com.hchen.superlyricx.network.** {
    <init>(...);
    <fields>;
}

# Hidden APIs & compileOnly symbols
-dontwarn android.os.ServiceManager
-dontwarn de.robv.android.xposed.XposedHelpers
-dontwarn io.github.libxposed.api.**
