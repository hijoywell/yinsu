# Kotlin serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class com.yinsu.app.**$$serializer { *; }
-keepclassmembers class com.yinsu.app.** {
    *** Companion;
}
-keepclasseswithmembers class com.yinsu.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**

# Coil
-dontwarn coil3.**

# The official OpenCV AAR has no consumer rules; its Java/JNI binding names must survive shrinking.
-keepclasseswithmembers,includedescriptorclasses class org.opencv.** {
    native <methods>;
}
-keep class org.opencv.core.CvException {
    <init>(java.lang.String);
}
