# Media3
-keep class androidx.media3.** { *; }

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**

# Kotlin Coroutines
-keepclassmembernames class kotlinx.** { volatile <fields>; }

# ===== 实时英文字幕：sherpa-onnx（JNI）=====
# Kotlin 绑定通过 native 方法与 .so 交互，类名/字段/方法签名都不能被裁改
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class com.k2fsa.sherpa.onnx.** {
    native <methods>;
}

# ===== Vosk / JNA =====
# Vosk 通过 JNA 动态映射 libvosk 的符号，JNA 大量使用反射
-keep class org.vosk.** { *; }
-keep class com.sun.jna.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class com.sun.jna.** {
    native <methods>;
}
-dontwarn com.sun.jna.**
-dontwarn org.vosk.**
# sherpa 的 Kotlin 封装里有一个「静音检测」工具类，依赖第三方 base 库（AudioUtils），
# 我们只走 acceptWaveform(float[]) 这条主路径，从不调用它，裁掉即可。
-dontwarn com.bihe0832.android.lib.**
