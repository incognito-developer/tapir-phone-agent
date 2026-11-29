# LiteRT-LM: the native library calls back into these classes (MessageCallback, InferenceCallback,
# BenchmarkInfo constructor) and reads config fields (SamplerConfig, ThinkingConfig, penalties) by
# name through JNI. Renaming or removing any of them breaks generation at run time.
-keep class com.google.ai.edge.litertlm.** { *; }
-keepclassmembers class com.google.ai.edge.litertlm.** { native <methods>; }
