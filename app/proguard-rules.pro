# Keep libadb + conscrypt + sun.security internals (reflection-heavy)
-keep class io.github.muntashirakon.adb.** { *; }
-keep class org.conscrypt.** { *; }
-keep class android.sun.security.** { *; }
-dontwarn org.conscrypt.**
-dontwarn android.sun.security.**
-dontwarn sun.misc.Unsafe
-dontwarn javax.naming.**

# Keep Android manifest components accessed across process boundaries
-keep class com.magicdex.SurfaceBridgeProvider { *; }
-keep class com.magicdex.MediaListenerService { *; }
