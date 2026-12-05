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
    /** Normalized route path ({@code /a/b}) or "" when the Activity has no route. */
    public final String route;
    /** The plugin's default page for {@code x2c://<pluginId>}. */
    public final boolean entry;

    /** Mirrors dev.x2c.plugin.api.PluginConfigChange; the compiler has no runtime dependency. */
    static final Map<String, Integer> CONFIG_CHANGE_MASKS = configChangeMasks();

    TransformedActivity(
            String internalName, String launchMode, String themeKey, String windowProfile) {
        this(internalName, launchMode, themeKey, windowProfile, Collections.<String>emptyList());
    }

    TransformedActivity(
            String internalName, String launchMode, String themeKey, String windowProfile,
            List<String> configChanges) {
        this(internalName, launchMode, themeKey, windowProfile, configChanges, "", false);
    }

    TransformedActivity(
            String internalName, String launchMode, String themeKey, String windowProfile,
            List<String> configChanges, String route, boolean entry) {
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
        this.route = normalizeRoute(route, className);
        this.entry = entry;
    }

    /** Mirrors dev.x2c.plugin.api.PluginRoutes#normalizePath. */
    static String normalizeRoute(String route, String className) {
        String value = route == null ? "" : route.trim();
        if (value.isEmpty() || value.equals("/")) return "";
        if (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        if (!value.matches("(/[A-Za-z0-9_-]+)+")) {
            throw new IllegalStateException("Invalid @X2cPluginActivity route \"" + route + "\" on "
                    + className + " (expected /segment[/segment...], segments [A-Za-z0-9_-])");
        }
        return value;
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
