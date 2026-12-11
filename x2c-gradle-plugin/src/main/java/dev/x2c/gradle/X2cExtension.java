package dev.x2c.gradle;

import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;

public abstract class X2cExtension {
    /** Defaults to true for a configured module; no settings or explicit false uses Resources. */
    public abstract Property<Boolean> getX2cEnable();

    /** Lower-case DSL spelling supported alongside x2cEnable. */
    public Property<Boolean> getX2cenable() { return getX2cEnable(); }

    /** True for resource-free/dynamic plugins; false for normal Android resource integration. */
    public abstract Property<Boolean> getPluginMode();

    /** Stable install/catalog identity. Required when the component transform plugin is applied. */
    public abstract Property<String> getPluginId();

    /** Package used by generated source. Defaults to the Android namespace plus ".x2c". */
    public abstract Property<String> getGeneratedPackage();

    /** Optional immutable CDN lock file. Required when bitmap resources are present. */
    public abstract RegularFileProperty getAssetLockFile();

    /** Optional typed constructor and setter contract for custom Views used by layout XML. */
    public abstract RegularFileProperty getCustomViewsFile();

    /** Minimum Android API used by the explicit DEX JAR task. */
    public abstract Property<Integer> getMinApi();

    /**
     * Extra directories laid out as {@code <abi>/lib*.so} to package into the plugin payload, such
     * as CMake outputs. The variant's {@code jniLibs} source directories are always included.
     */
    public abstract ConfigurableFileCollection getNativeLibraryDirectories();

    /**
     * Rejects 64-bit plugin native libraries that are not aligned for 16 KB pages. Defaults to true;
     * a library that fails this check cannot be loaded on 16 KB devices.
     */
    public abstract Property<Boolean> getRequireNative16KbAlignment();
}
