# ProGuard rules for Code Agent

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.fish.codeagent.**$$serializer { *; }
-keepclassmembers class com.fish.codeagent.** {
    *** Companion;
}
-keepclasseswithmembers class com.fish.codeagent.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class * implements kotlinx.serialization.KSerializer { *; }
-keepclassmembers enum com.fish.codeagent.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Room entities and generated DAOs
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-dontwarn androidx.room.paging.**

# Termux terminal JNI callbacks
-keep class com.termux.terminal.JNI { *; }
-keepclassmembers class com.termux.terminal.** {
    native <methods>;
}

# OkHttp optional platform warnings
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
