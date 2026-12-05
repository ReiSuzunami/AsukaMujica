# mygo_core: targeted keep rules for JNI and reflection entry points only.

# Found by the Asuka host by class name (AsukaModuleProvider).
-keep class mygo_core.AsukaModule { *; }

# JNI: natives are registered by name in JNI_OnLoad (RegisterNatives), and
# libmygojni.so calls back into onHostCallback from Go threads.
-keep class mygo_core.runtime.NativeBridge {
    native <methods>;
    public static java.lang.String onHostCallback(java.lang.String, java.lang.String);
    public static byte[] onHostCallbackRaw(byte[], byte[]);
}

# Manifest components (also kept by AAPT's generated rules; explicit for clarity).
-keep class mygo_core.player.MyGoMediaSessionService { *; }
-keep class mygo_core.auth.WebSignInActivity { *; }
