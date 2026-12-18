# Kotlinx serialization DTOs are resolved by the compiler plugin; nothing to keep.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class com.freezer.mobile.data.api.** {
    *** Companion;
}
-keepclasseswithmembers class com.freezer.mobile.data.api.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.freezer.mobile.**$$serializer { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
