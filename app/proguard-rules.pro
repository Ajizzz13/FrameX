# JNI entry points called from Rust and C++.
-keep class io.framex.app.bridge.FrameXNative { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Oboe mic callback invoked from the C++ capture thread.
-keep interface io.framex.app.audio.MicSink { *; }
-keep class * implements io.framex.app.audio.MicSink { *; }
-keepclasseswithmembers class io.framex.app.audio.** {
    public void onMicPcm(byte[], int, long);
}

-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-dontwarn org.slf4j.**
