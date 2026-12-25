# The native code creates ProcessOutput and looks up its constructor by signature via JNI
# (GetMethodID in MicroFrontend.cpp), so R8 must not rename or strip it.
-keep class com.example.microfeatures.** { *; }
