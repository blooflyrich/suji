# Keep JNI bridge methods & callback signatures invoked from Rust libsuji_android.so
-keep class com.suji.notes.core.SujiBridge { *; }
-keep interface com.suji.notes.core.CoreEventCallback { *; }
-keep class * implements com.suji.notes.core.CoreEventCallback {
    public void onCoreEvent(java.lang.String, java.lang.String);
}

# Keep kotlinx.serialization models
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.suji.notes.core.**$$serializer { *; }
-keepclassmembers class com.suji.notes.core.** {
    *** Companion;
}
-keepclasseswithmembers class com.suji.notes.core.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.suji.notes.ui.media.AnnotationDoc* { *; }
-keepclassmembers class com.suji.notes.ui.media.AnnotationDoc* {
    *** Companion;
}

# Keep Coil 3 ServiceLoader fetchers/decoders & Telephoto zoomable classes
-keep class coil3.** { *; }
-keep class * implements coil3.util.FetcherServiceLoaderTarget { *; }
-keep class * implements coil3.util.DecoderServiceLoaderTarget { *; }
-keep class me.saket.telephoto.** { *; }

# Keep JLaTeXMath reflection / asset classes
-keep class org.scilab.forge.jlatexmath.** { *; }
-keep class ru.noties.jlatexmath.** { *; }
-dontwarn org.scilab.forge.jlatexmath.**
-dontwarn java.awt.**
-dontwarn javax.swing.**

# Keep ONNX Runtime Android JNI classes & native method signatures
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
