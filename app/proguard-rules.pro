# Keep Xposed entrypoint, CLI entrypoint, serialized cache enum, and JNI native bridge.
-keep class com.ez.gboardw.hook.EngineHook { *; }
-keep class com.ez.gboardw.hook.ResolverCli { public static void main(java.lang.String[]); }
-keep enum com.ez.gboardw.hook.Status { *; }
-keep class com.ez.gboardw.engine.NativeEngine { *; }
-keep class org.luckypray.dexkit.** { *; }
-dontwarn io.github.libxposed.annotation.**
-dontwarn dalvik.system.**
