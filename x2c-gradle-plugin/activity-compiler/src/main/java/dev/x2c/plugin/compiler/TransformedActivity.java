package dev.x2c.plugin.compiler;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Compiler result independent of Android runtime classes. */
public final class TransformedActivity implements Comparable<TransformedActivity> {
    public final String className;
    public final String internalName;
    public final String launchMode;
    public final String themeKey;
    public final String windowProfile;
    /** {@code PluginConfigChange} names handled by the Activity itself; empty means recreate. */
    public final List<String> configChanges;
    /** Matching {@code ActivityInfo.CONFIG_*} mask. */
    public final int configChangesMask;

    /** Mirrors dev.x2c.plugin.api.PluginConfigChange; the compiler has no runtime dependency. */
    static final Map<String, Integer> CONFIG_CHANGE_MASKS = configChangeMasks();

    TransformedActivity(
            String internalName, String launchMode, String themeKey, String windowProfile) {
        this(internalName, launchMode, themeKey, windowProfile, Collections.<String>emptyList());
    }

    TransformedActivity(
            String internalName, String launchMode, String themeKey, String windowProfile,
            List<String> configChanges) {
        this.internalName = Objects.requireNonNull(internalName, "internalName");
        this.className = internalName.replace('/', '.');
        this.launchMode = Objects.requireNonNull(launchMode, "launchMode");
        this.themeKey = Objects.requireNonNull(themeKey, "themeKey");
        this.windowProfile = Objects.requireNonNull(windowProfile, "windowProfile");
        int mask = 0;
        for (String change : configChanges) {
            Integer bit = CONFIG_CHANGE_MASKS.get(change);
            if (bit == null) {
                throw new IllegalStateException("Unknown @X2cPluginActivity configChanges value "
                        + change + " on " + className);
            }
            mask |= bit.intValue();
        }
        this.configChanges = Collections.unmodifiableList(new java.util.ArrayList<String>(configChanges));
        this.configChangesMask = mask;
    }

    /** Container family key: config-handling Activities use a separate container pool. */
    String containerFamily() {
        return configChangesMask == 0 ? windowProfile : windowProfile + "_CONFIG";
    }

    private static Map<String, Integer> configChangeMasks() {
        Map<String, Integer> masks = new LinkedHashMap<String, Integer>();
        masks.put("MCC", 0x0001);
        masks.put("MNC", 0x0002);
        masks.put("LOCALE", 0x0004);
        masks.put("TOUCHSCREEN", 0x0008);
        masks.put("KEYBOARD", 0x0010);
        masks.put("KEYBOARD_HIDDEN", 0x0020);
        masks.put("NAVIGATION", 0x0040);
        masks.put("ORIENTATION", 0x0080);
        masks.put("SCREEN_LAYOUT", 0x0100);
        masks.put("UI_MODE", 0x0200);
        masks.put("SCREEN_SIZE", 0x0400);
        masks.put("SMALLEST_SCREEN_SIZE", 0x0800);
        masks.put("DENSITY", 0x1000);
        masks.put("LAYOUT_DIRECTION", 0x2000);
        masks.put("COLOR_MODE", 0x4000);
        masks.put("FONT_SCALE", 0x40000000);
        return Collections.unmodifiableMap(masks);
    }

    @Override public int compareTo(TransformedActivity other) {
        return className.compareTo(other.className);
    }
}
