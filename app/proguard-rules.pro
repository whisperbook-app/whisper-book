-keepclasseswithmembernames class * {
    native <methods>;
}
-dontwarn org.bouncycastle.**
-dontwarn javax.activation.**
-dontwarn com.gemalto.jp2.JP2Decoder

# Sherpa JNI looks up model/config fields and the typed callback by name.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class com.whisperbook.app.engine.speech.KittenCancellationCallback { *; }

# Commons Compress optional Zstandard backend is unused: packs allow only ZIP/tar.bz2.
-dontwarn com.github.luben.zstd.**
