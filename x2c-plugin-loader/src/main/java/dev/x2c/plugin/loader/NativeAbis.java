package dev.x2c.plugin.loader;

import android.content.Context;
import android.os.Build;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * ABIs whose native libraries the current process can load.
 *
 * <p>This is a property of the process, not of the device: a host APK that ships only 32-bit
 * libraries runs as a 32-bit process on a 64-bit phone and cannot load a 64-bit plugin library.</p>
 */
public final class NativeAbis {
    private NativeAbis() {}

    /** Loadable ABIs, most preferred first; the host's own primary ABI leads when it is known. */
    public static List<String> ofProcess(Context context) {
        String[] supported = is64BitProcess()
                ? Build.SUPPORTED_64_BIT_ABIS : Build.SUPPORTED_32_BIT_ABIS;
        List<String> abis = new ArrayList<String>();
        String primary = primaryAbi(context);
        for (String abi : supported) {
            if (abi.equals(primary)) abis.add(abi);
        }
        for (String abi : supported) {
            if (!abis.contains(abi)) abis.add(abi);
        }
        return Collections.unmodifiableList(abis);
    }

    private static boolean is64BitProcess() {
        if (Build.VERSION.SDK_INT >= 23) return android.os.Process.is64Bit();
        // API 21-22 have no public query; the runtime query below is unrestricted there.
        try {
            Class<?> runtime = Class.forName("dalvik.system.VMRuntime");
            Object instance = runtime.getMethod("getRuntime").invoke(null);
            return (Boolean) runtime.getMethod("is64Bit").invoke(instance);
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            String architecture = System.getProperty("os.arch", "");
            return architecture.contains("64");
        }
    }

    /** The package manager names the host library directory after its primary instruction set. */
    private static String primaryAbi(Context context) {
        if (context == null || context.getApplicationInfo() == null) return null;
        String directory = context.getApplicationInfo().nativeLibraryDir;
        if (directory == null) return null;
        String instructionSet = new File(directory).getName();
        if ("arm64".equals(instructionSet)) return "arm64-v8a";
        if ("arm".equals(instructionSet)) return "armeabi-v7a";
        if ("x86".equals(instructionSet) || "x86_64".equals(instructionSet)
                || "riscv64".equals(instructionSet)) {
            return instructionSet;
        }
        return null;
    }
}
