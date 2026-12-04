package dev.x2c.plugin.runtime;

import dev.x2c.plugin.api.PluginConfigChange;

/**
 * Emulates {@code android:configChanges} for a plugin Activity hosted by a config-handling
 * container, which itself declares every {@link PluginConfigChange}.
 */
final class ConfigChangePolicy {
    private ConfigChangePolicy() {}

    /**
     * @param changes {@code Configuration.diff} between the previous and the new configuration;
     *     bits outside {@link PluginConfigChange#ALL_MASK} (hidden window/asset bits) are ignored
     * @param declared the plugin Activity's declared mask
     * @return true when a native Activity with this declaration would be recreated
     */
    static boolean requiresRecreate(int changes, int declared) {
        return (changes & PluginConfigChange.ALL_MASK & ~declared) != 0;
    }
}
