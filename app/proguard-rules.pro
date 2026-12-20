# R8 rules for the release build.
#
# Names are NOT obfuscated: the app is open source (nothing to hide) and the crash log (CrashLog) stays readable
# with the real class names. All of the saving comes from removing what is never used (above all the extended
# icon set), not from shortening names.
-dontobfuscate

# file names and line numbers in stack traces
-keepattributes SourceFile,LineNumberTable

# optional classes that do not exist on Android and are never called (silenced so the build does not stop)
-dontwarn javax.annotation.**
-dontwarn org.jetbrains.annotations.**
-dontwarn com.google.zxing.**
