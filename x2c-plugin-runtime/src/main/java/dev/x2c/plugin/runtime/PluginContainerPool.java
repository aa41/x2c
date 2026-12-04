package dev.x2c.plugin.runtime;

import dev.x2c.plugin.api.PluginLaunchMode;

/** Type-safe lookup table matching the 128 Activity declarations in the runtime Manifest. */
final class PluginContainerPool {
    /** Indexed by {@link ContainerFamily#ordinal()}, {@link PluginLaunchMode#ordinal()}, slot. */
    @SuppressWarnings("unchecked")
    private static final Class<? extends PluginContainerActivity>[][][] CONTAINERS =
            new Class[][][] {
        {
            {
                    PluginContainerActivities.Standard0.class,
                    PluginContainerActivities.Standard1.class,
                    PluginContainerActivities.Standard2.class,
                    PluginContainerActivities.Standard3.class,
                    PluginContainerActivities.Standard4.class,
                    PluginContainerActivities.Standard5.class,
                    PluginContainerActivities.Standard6.class,
                    PluginContainerActivities.Standard7.class
            },
            {
                    PluginContainerActivities.SingleTop0.class,
                    PluginContainerActivities.SingleTop1.class,
                    PluginContainerActivities.SingleTop2.class,
                    PluginContainerActivities.SingleTop3.class,
                    PluginContainerActivities.SingleTop4.class,
                    PluginContainerActivities.SingleTop5.class,
                    PluginContainerActivities.SingleTop6.class,
                    PluginContainerActivities.SingleTop7.class
            },
            {
                    PluginContainerActivities.SingleTask0.class,
                    PluginContainerActivities.SingleTask1.class,
                    PluginContainerActivities.SingleTask2.class,
                    PluginContainerActivities.SingleTask3.class,
                    PluginContainerActivities.SingleTask4.class,
                    PluginContainerActivities.SingleTask5.class,
                    PluginContainerActivities.SingleTask6.class,
                    PluginContainerActivities.SingleTask7.class
            },
            {
                    PluginContainerActivities.SingleInstance0.class,
                    PluginContainerActivities.SingleInstance1.class,
                    PluginContainerActivities.SingleInstance2.class,
                    PluginContainerActivities.SingleInstance3.class,
                    PluginContainerActivities.SingleInstance4.class,
                    PluginContainerActivities.SingleInstance5.class,
                    PluginContainerActivities.SingleInstance6.class,
                    PluginContainerActivities.SingleInstance7.class
            }
        },
        {
            {
                    PluginContainerActivities.TranslucentStandard0.class,
                    PluginContainerActivities.TranslucentStandard1.class,
                    PluginContainerActivities.TranslucentStandard2.class,
                    PluginContainerActivities.TranslucentStandard3.class,
                    PluginContainerActivities.TranslucentStandard4.class,
                    PluginContainerActivities.TranslucentStandard5.class,
                    PluginContainerActivities.TranslucentStandard6.class,
                    PluginContainerActivities.TranslucentStandard7.class
            },
            {
                    PluginContainerActivities.TranslucentSingleTop0.class,
                    PluginContainerActivities.TranslucentSingleTop1.class,
                    PluginContainerActivities.TranslucentSingleTop2.class,
                    PluginContainerActivities.TranslucentSingleTop3.class,
                    PluginContainerActivities.TranslucentSingleTop4.class,
                    PluginContainerActivities.TranslucentSingleTop5.class,
                    PluginContainerActivities.TranslucentSingleTop6.class,
                    PluginContainerActivities.TranslucentSingleTop7.class
            },
            {
                    PluginContainerActivities.TranslucentSingleTask0.class,
                    PluginContainerActivities.TranslucentSingleTask1.class,
                    PluginContainerActivities.TranslucentSingleTask2.class,
                    PluginContainerActivities.TranslucentSingleTask3.class,
                    PluginContainerActivities.TranslucentSingleTask4.class,
                    PluginContainerActivities.TranslucentSingleTask5.class,
                    PluginContainerActivities.TranslucentSingleTask6.class,
                    PluginContainerActivities.TranslucentSingleTask7.class
            },
            {
                    PluginContainerActivities.TranslucentSingleInstance0.class,
                    PluginContainerActivities.TranslucentSingleInstance1.class,
                    PluginContainerActivities.TranslucentSingleInstance2.class,
                    PluginContainerActivities.TranslucentSingleInstance3.class,
                    PluginContainerActivities.TranslucentSingleInstance4.class,
                    PluginContainerActivities.TranslucentSingleInstance5.class,
                    PluginContainerActivities.TranslucentSingleInstance6.class,
                    PluginContainerActivities.TranslucentSingleInstance7.class
            }
        },
        {
            {
                    PluginContainerActivities.ConfigStandard0.class,
                    PluginContainerActivities.ConfigStandard1.class,
                    PluginContainerActivities.ConfigStandard2.class,
                    PluginContainerActivities.ConfigStandard3.class,
                    PluginContainerActivities.ConfigStandard4.class,
                    PluginContainerActivities.ConfigStandard5.class,
                    PluginContainerActivities.ConfigStandard6.class,
                    PluginContainerActivities.ConfigStandard7.class
            },
            {
                    PluginContainerActivities.ConfigSingleTop0.class,
                    PluginContainerActivities.ConfigSingleTop1.class,
                    PluginContainerActivities.ConfigSingleTop2.class,
                    PluginContainerActivities.ConfigSingleTop3.class,
                    PluginContainerActivities.ConfigSingleTop4.class,
                    PluginContainerActivities.ConfigSingleTop5.class,
                    PluginContainerActivities.ConfigSingleTop6.class,
                    PluginContainerActivities.ConfigSingleTop7.class
            },
            {
                    PluginContainerActivities.ConfigSingleTask0.class,
                    PluginContainerActivities.ConfigSingleTask1.class,
                    PluginContainerActivities.ConfigSingleTask2.class,
                    PluginContainerActivities.ConfigSingleTask3.class,
                    PluginContainerActivities.ConfigSingleTask4.class,
                    PluginContainerActivities.ConfigSingleTask5.class,
                    PluginContainerActivities.ConfigSingleTask6.class,
                    PluginContainerActivities.ConfigSingleTask7.class
            },
            {
                    PluginContainerActivities.ConfigSingleInstance0.class,
                    PluginContainerActivities.ConfigSingleInstance1.class,
                    PluginContainerActivities.ConfigSingleInstance2.class,
                    PluginContainerActivities.ConfigSingleInstance3.class,
                    PluginContainerActivities.ConfigSingleInstance4.class,
                    PluginContainerActivities.ConfigSingleInstance5.class,
                    PluginContainerActivities.ConfigSingleInstance6.class,
                    PluginContainerActivities.ConfigSingleInstance7.class
            }
        },
        {
            {
                    PluginContainerActivities.TranslucentConfigStandard0.class,
                    PluginContainerActivities.TranslucentConfigStandard1.class,
                    PluginContainerActivities.TranslucentConfigStandard2.class,
                    PluginContainerActivities.TranslucentConfigStandard3.class,
                    PluginContainerActivities.TranslucentConfigStandard4.class,
                    PluginContainerActivities.TranslucentConfigStandard5.class,
                    PluginContainerActivities.TranslucentConfigStandard6.class,
                    PluginContainerActivities.TranslucentConfigStandard7.class
            },
            {
                    PluginContainerActivities.TranslucentConfigSingleTop0.class,
                    PluginContainerActivities.TranslucentConfigSingleTop1.class,
                    PluginContainerActivities.TranslucentConfigSingleTop2.class,
                    PluginContainerActivities.TranslucentConfigSingleTop3.class,
                    PluginContainerActivities.TranslucentConfigSingleTop4.class,
                    PluginContainerActivities.TranslucentConfigSingleTop5.class,
                    PluginContainerActivities.TranslucentConfigSingleTop6.class,
                    PluginContainerActivities.TranslucentConfigSingleTop7.class
            },
            {
                    PluginContainerActivities.TranslucentConfigSingleTask0.class,
                    PluginContainerActivities.TranslucentConfigSingleTask1.class,
                    PluginContainerActivities.TranslucentConfigSingleTask2.class,
                    PluginContainerActivities.TranslucentConfigSingleTask3.class,
                    PluginContainerActivities.TranslucentConfigSingleTask4.class,
                    PluginContainerActivities.TranslucentConfigSingleTask5.class,
                    PluginContainerActivities.TranslucentConfigSingleTask6.class,
                    PluginContainerActivities.TranslucentConfigSingleTask7.class
            },
            {
                    PluginContainerActivities.TranslucentConfigSingleInstance0.class,
                    PluginContainerActivities.TranslucentConfigSingleInstance1.class,
                    PluginContainerActivities.TranslucentConfigSingleInstance2.class,
                    PluginContainerActivities.TranslucentConfigSingleInstance3.class,
                    PluginContainerActivities.TranslucentConfigSingleInstance4.class,
                    PluginContainerActivities.TranslucentConfigSingleInstance5.class,
                    PluginContainerActivities.TranslucentConfigSingleInstance6.class,
                    PluginContainerActivities.TranslucentConfigSingleInstance7.class
            }
        }
    };

    private PluginContainerPool() {}

    static Class<? extends PluginContainerActivity> container(
            ContainerFamily family, PluginLaunchMode mode, int slot) {
        if (slot < 0 || slot >= 8) throw new IllegalArgumentException("Invalid slot: " + slot);
        return CONTAINERS[family.ordinal()][mode.ordinal()][slot];
    }

    /** Reverse lookup used when the framework recreates a container from its saved record. */
    static Location locate(Class<?> containerClass) {
        ContainerFamily[] families = ContainerFamily.values();
        PluginLaunchMode[] modes = PluginLaunchMode.values();
        for (int family = 0; family < CONTAINERS.length; family++) {
            for (int mode = 0; mode < CONTAINERS[family].length; mode++) {
                for (int slot = 0; slot < CONTAINERS[family][mode].length; slot++) {
                    if (CONTAINERS[family][mode][slot] == containerClass) {
                        return new Location(families[family], modes[mode], slot);
                    }
                }
            }
        }
        return null;
    }

    static final class Location {
        final ContainerFamily family;
        final PluginLaunchMode mode;
        final int slot;

        Location(ContainerFamily family, PluginLaunchMode mode, int slot) {
            this.family = family;
            this.mode = mode;
            this.slot = slot;
        }
    }
}
