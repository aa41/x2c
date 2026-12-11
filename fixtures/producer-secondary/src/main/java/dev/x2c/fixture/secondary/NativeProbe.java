package dev.x2c.fixture.secondary;

import java.io.File;

/**
 * JNI probe whose libraries are delivered inside this plugin's payload, not in the host APK.
 *
 * <p>The library is loaded on first use from a plugin class, so {@code System.loadLibrary} resolves
 * it through the plugin ClassLoader's library search path.</p>
 */
final class NativeProbe {
    private static final int TOKEN = 20261212;
    private static boolean loaded;

    private NativeProbe() {}

    static synchronized String run(File hostNativeLibraryDirectory) {
        try {
            if (!loaded) {
                System.loadLibrary("x2c_native_probe");
                loaded = true;
            }
            int sum = add(40, 2);
            int token = callBack();
            // The host APK must not carry the probe; it can only come from the plugin payload.
            boolean fromPlugin = !new File(
                    hostNativeLibraryDirectory, "libx2c_native_probe.so").exists();
            boolean pass = sum == 42 && token == TOKEN && fromPlugin;
            return "Native so=" + (pass ? "PASS" : "FAIL")
                    + "\nabi=" + abi() + " · pageSize=" + pageSize()
                    + "\nsibling add(40,2)=" + sum
                    + " · JNI callback=" + (token == TOKEN ? "plugin ClassLoader" : token)
                    + " · source=" + (fromPlugin ? "plugin payload" : "host APK");
        } catch (UnsatisfiedLinkError | RuntimeException error) {
            return "Native so=FAIL\n" + error.getClass().getSimpleName() + ": "
                    + error.getMessage();
        }
    }

    /** Called from native code through FindClass on the calling ClassLoader. */
    static int token() {
        return TOKEN;
    }

    private static native String abi();

    private static native int pageSize();

    private static native int add(int left, int right);

    private static native int callBack();
}
