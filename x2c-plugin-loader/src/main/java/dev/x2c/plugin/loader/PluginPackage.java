package dev.x2c.plugin.loader;

import java.io.File;
import java.util.Objects;

/** A verified, immutable server-delivered DEX payload (plus native libraries) ready for DexClassLoader. */
public final class PluginPackage {
    public final String pluginId;
    public final long versionCode;
    public final String versionName;
    public final int runtimeAbiVersion;
    public final String dependencyClosureSha256;
    public final String sha256;
    public final File dexFile;
    /**
     * Directory of the verified, read-only native libraries extracted for this process ABI, or null
     * when the payload packages none. Pass it as the ClassLoader library search path.
     */
    public final File nativeLibraryDirectory;

    PluginPackage(PluginDescriptor descriptor, File dexFile, File nativeLibraryDirectory) {
        Objects.requireNonNull(descriptor, "descriptor");
        this.pluginId = descriptor.pluginId;
        this.versionCode = descriptor.versionCode;
        this.versionName = descriptor.versionName;
        this.runtimeAbiVersion = descriptor.runtimeAbiVersion;
        this.dependencyClosureSha256 = descriptor.dependencyClosureSha256;
        this.sha256 = descriptor.sha256;
        this.dexFile = Objects.requireNonNull(dexFile, "dexFile");
        this.nativeLibraryDirectory = nativeLibraryDirectory;
    }
}
