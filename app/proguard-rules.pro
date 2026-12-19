# Keep sherpa-onnx JNI classes and native callbacks
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**

# Keep ONNX Runtime JNI
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# Keep ML Kit & Firebase ComponentRegistrars (offline translation fallback)
-keep class com.google.mlkit.** { *; }
-keep class com.google.firebase.** { *; }
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}

# Keep Kotlin Serialization models
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-keep class com.livetranslate.pro.core.common.model.** { *; }
-keep class com.livetranslate.pro.core.packs.** { *; }
-keep class com.livetranslate.pro.core.glossary.** { *; }
