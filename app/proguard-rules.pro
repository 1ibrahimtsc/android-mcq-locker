# Keep Gson data models from being obfuscated if minification is enabled later
-keep class com.mcqlocker.app.model.** { *; }

# Keep Supabase Kotlinx Serialization DTOs and serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.mcqlocker.app.supabase.**$$serializer { *; }
-keepclassmembers class com.mcqlocker.app.supabase.** {
    *** Companion;
}
-keepclasseswithmembers class com.mcqlocker.app.supabase.** {
    kotlinx.serialization.KSerializer serializer(...);
}
