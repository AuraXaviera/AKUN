# Keep JNI native methods invoked from Rust akun-ffi
-keep class id.pribadi.akun.core.AkunNative {
    native <methods>;
}

# Keep WorkManager workers and BroadcastReceivers referenced in AndroidManifest.xml
-keep class id.pribadi.akun.reminder.** { *; }
-keep class id.pribadi.akun.bridge.** { *; }

# Keep ViewBinding classes used via reflection
-keepclassmembers class * implements androidx.viewbinding.ViewBinding {
    public static *** inflate(...);
    public static *** bind(...);
}
