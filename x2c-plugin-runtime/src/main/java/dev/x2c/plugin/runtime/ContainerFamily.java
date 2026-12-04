package dev.x2c.plugin.runtime;

import dev.x2c.plugin.api.PluginWindowProfile;

/**
 * Manifest container pool families: Window profile x whether the container declares
 * {@code configChanges}. The names of the two original families equal the
 * {@link PluginWindowProfile} names so persisted slot records stay valid.
 */
enum ContainerFamily {
    OPAQUE(false, false),
    TRANSLUCENT(true, false),
    OPAQUE_CONFIG(false, true),
    TRANSLUCENT_CONFIG(true, true);

    final boolean translucent;
    final boolean handlesConfigChanges;

    ContainerFamily(boolean translucent, boolean handlesConfigChanges) {
        this.translucent = translucent;
        this.handlesConfigChanges = handlesConfigChanges;
    }

    static ContainerFamily of(PluginWindowProfile profile, int configChanges) {
        boolean translucent = profile == PluginWindowProfile.TRANSLUCENT;
        if (configChanges == 0) return translucent ? TRANSLUCENT : OPAQUE;
        return translucent ? TRANSLUCENT_CONFIG : OPAQUE_CONFIG;
    }
}
