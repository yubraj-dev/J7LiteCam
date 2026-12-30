# Keep JNI entry points called from native code (none currently) and NativeStacker declarations.
-keep class com.j7lite.cam.NativeStacker {
    native <methods>;
}
