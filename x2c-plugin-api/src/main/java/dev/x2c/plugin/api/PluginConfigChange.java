package dev.x2c.plugin.api;

/**
 * Configuration changes a plugin Activity handles itself, mirroring {@code android:configChanges}.
 *
 * <p>Declaring any value places the Activity in a host container that receives these changes in
 * {@code onConfigurationChanged} instead of being recreated. Changes that are not declared still
 * recreate the Activity, exactly like a native Activity. Only flags available since API 26 are
 * offered so that hosts with older compileSdk values can merge the container Manifest.</p>
 */
public enum PluginConfigChange {
    MCC(0x0001),
    MNC(0x0002),
    LOCALE(0x0004),
    TOUCHSCREEN(0x0008),
    KEYBOARD(0x0010),
    KEYBOARD_HIDDEN(0x0020),
    NAVIGATION(0x0040),
    ORIENTATION(0x0080),
    SCREEN_LAYOUT(0x0100),
    UI_MODE(0x0200),
    SCREEN_SIZE(0x0400),
    SMALLEST_SCREEN_SIZE(0x0800),
    DENSITY(0x1000),
    LAYOUT_DIRECTION(0x2000),
    COLOR_MODE(0x4000),
    FONT_SCALE(0x40000000);

    /** Union of every value; equals the {@code configChanges} of config-handling containers. */
    public static final int ALL_MASK = allMask();

    /** The matching {@code android.content.pm.ActivityInfo.CONFIG_*} bit. */
    public final int mask;

    PluginConfigChange(int mask) {
        this.mask = mask;
    }

    public static int mask(PluginConfigChange... changes) {
        int result = 0;
        for (PluginConfigChange change : changes) result |= change.mask;
        return result;
    }

    private static int allMask() {
        int result = 0;
        for (PluginConfigChange change : values()) result |= change.mask;
        return result;
    }
}
