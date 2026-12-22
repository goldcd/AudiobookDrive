# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.goldcd.audiobookdrive.**$$serializer { *; }
-keepclassmembers class com.goldcd.audiobookdrive.** {
    *** Companion;
}
-keepclasseswithmembers class com.goldcd.audiobookdrive.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Jetpack Glance Widget Receivers & ActionCallbacks (instantiated via reflection)
-keep class * extends androidx.glance.appwidget.GlanceAppWidgetReceiver { *; }
-keep class * implements androidx.glance.appwidget.action.ActionCallback { *; }

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
