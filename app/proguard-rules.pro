# kotlinx.serialization keeps generated serializers through its bundled consumer rules.
# commonmark uses reflection-free visitors; nothing extra to keep.

# The voice interaction and recognition services are referenced from XML metadata only.
-keep class nl.bartvandermeeren.dudan.assist.** { *; }
-keep class nl.bartvandermeeren.aight.assist.** { *; }

-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# sherpa-onnx reads its config objects and calls back into Kotlin from JNI by name.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class kotlin.jvm.functions.Function1 { *; }
-keep class nl.bartvandermeeren.dudan.voice.SherpaVoice$Sink { java.lang.Integer invoke(float[]); }

# WebRTC JNI calls Java callbacks and generated bindings by their original names.
-keep class org.webrtc.** { *; }
# The native library also looks up JniZero and its helpers during JNI_OnLoad.
-keepclasseswithmembers class org.jni_zero.** {
    @org.jni_zero.CalledByNative <methods>;
}
