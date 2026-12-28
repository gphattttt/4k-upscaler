# ProGuard / R8 rules for Upscaler4K

# Preserve native JNI methods across all classes
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Preserve NCNN JNI bridge class and all native entry points
-keep,includedescriptorclasses class com.upscaler4k.engine.NcnnNativeBridge {
    *;
}

# Preserve C++ -> Kotlin progress callback interface and all implementations (called via JNI GetMethodID)
-keep interface com.upscaler4k.engine.NcnnNativeBridge$ProgressCallback {
    *;
}
-keep class * implements com.upscaler4k.engine.NcnnNativeBridge$ProgressCallback {
    public void onProgress(int, int, float);
}
-keepclassmembers class * implements com.upscaler4k.engine.NcnnNativeBridge$ProgressCallback {
    public void onProgress(int, int, float);
}

# Preserve kotlinx.serialization models used to read/write models.json
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-dontnote kotlinx.serialization.AnnotationsKt

-keep,includedescriptorclasses class com.upscaler4k.model.ModelSpec** {
    *;
}
-keep,includedescriptorclasses class com.upscaler4k.model.ModelCatalog** {
    *;
}
-keep,includedescriptorclasses class com.upscaler4k.model.ModelCategory** {
    *;
}

# Keep generated kotlinx.serialization serializers and Companion serializer() hooks
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.upscaler4k.model.**$$serializer {
    *;
}
-keepclassmembers class com.upscaler4k.model.** {
    *** Companion;
}
-keepclasseswithmembers class com.upscaler4k.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
