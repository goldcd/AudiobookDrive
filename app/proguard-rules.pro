# Keep source line numbers in stack traces for Play Console crash reporting
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# AndroidX Room / WorkManager (used transitively by Jetpack Glance AppWidget)
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Database class * { *; }
-dontwarn androidx.room.paging.**

# AndroidX DataStore Protobuf (used transitively by Jetpack Glance state store)
-keepclassmembers class * extends androidx.datastore.preferences.protobuf.GeneratedMessageLite {
    <fields>;
    <methods>;
}

# AndroidX Lifecycle ViewModels (instantiated reflectively by AndroidViewModelFactory)
-keep class * extends androidx.lifecycle.ViewModel {
    <init>();
    <init>(android.app.Application);
    <init>(androidx.lifecycle.SavedStateHandle);
    <init>(android.app.Application, androidx.lifecycle.SavedStateHandle);
}

# Kotlinx Serialization (including private @Serializable DTOs)
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}

-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class com.goldcd.audiobookdrive.**$$serializer { *; }
-keep @kotlinx.serialization.Serializable class com.goldcd.audiobookdrive.** { *; }

# Jetpack Glance Widget Receivers, Widgets & ActionCallbacks (instantiated via reflection)
-keep class * extends androidx.glance.appwidget.GlanceAppWidgetReceiver { *; }
-keep class * extends androidx.glance.appwidget.GlanceAppWidget { *; }
-keep class * implements androidx.glance.appwidget.action.ActionCallback { *; }

# Media3 / Android Auto Services & ContentProviders
-keep class com.goldcd.audiobookdrive.playback.PlaybackService { *; }
-keep class com.goldcd.audiobookdrive.playback.CoverArtContentProvider { *; }

# AndroidX EdgeToEdge & Window Insets:
# Preserve EdgeToEdge.enable(...) and AndroidX backward-compatibility shims in their
# original androidx.* packages so Google Play Console's static edge-to-edge analyzer
# detects enableEdgeToEdge() and does not misattribute pre-API-35 fallback shims as app code.
-keep class androidx.activity.EdgeToEdge** { *; }
-keep class androidx.activity.SystemBarStyle** { *; }
-keepnames class androidx.activity.** { *; }
-keepnames class androidx.core.view.** { *; }
-keepnames class androidx.compose.ui.window.** { *; }

# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
