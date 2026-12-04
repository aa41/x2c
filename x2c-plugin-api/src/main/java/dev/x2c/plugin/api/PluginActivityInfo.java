package dev.x2c.plugin.api;

import java.util.Objects;

/** Immutable generated metadata for one transformed plugin Activity. */
public final class PluginActivityInfo {
    public final String className;
    public final PluginLaunchMode launchMode;
    public final String themeKey;
    public final PluginWindowProfile windowProfile;
    /** {@link PluginConfigChange} mask handled by the Activity itself; 0 means recreate. */
    public final int configChanges;

    public PluginActivityInfo(
            String className, PluginLaunchMode launchMode, String themeKey) {
        this(className, launchMode, themeKey, PluginWindowProfile.OPAQUE);
    }

    public PluginActivityInfo(
            String className,
            PluginLaunchMode launchMode,
            String themeKey,
            PluginWindowProfile windowProfile) {
        this(className, launchMode, themeKey, windowProfile, 0);
    }

    public PluginActivityInfo(
            String className,
            PluginLaunchMode launchMode,
            String themeKey,
            PluginWindowProfile windowProfile,
            int configChanges) {
        if ((configChanges & ~PluginConfigChange.ALL_MASK) != 0) {
            throw new IllegalArgumentException("Unsupported configChanges mask: 0x"
                    + Integer.toHexString(configChanges));
        }
        this.configChanges = configChanges;
        this.className = Objects.requireNonNull(className, "className");
        this.launchMode = Objects.requireNonNull(launchMode, "launchMode");
        this.themeKey = Objects.requireNonNull(themeKey, "themeKey");
        this.windowProfile = Objects.requireNonNull(windowProfile, "windowProfile");
    }

    /** True when the Activity runs in a container that forwards configuration changes. */
    public boolean handlesConfigChanges() {
        return configChanges != 0;
    }
}
