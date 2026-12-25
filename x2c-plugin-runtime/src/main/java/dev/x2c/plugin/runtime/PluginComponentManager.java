package dev.x2c.plugin.runtime;

import android.content.Context;
import dev.x2c.plugin.api.PluginActivityInfo;
import dev.x2c.plugin.api.PluginComponentRegistry;
import dev.x2c.plugin.loader.PluginException;
import dev.x2c.runtime.PluginThemeRegistry;
import dev.x2c.runtime.X2cEvent;
import dev.x2c.runtime.X2cEvent.ErrorCodes;
import dev.x2c.runtime.X2cMonitor;
import dev.x2c.runtime.X2cSafety;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Installs the generated component registry once for an isolated plugin ClassLoader.
 *
 * <p>The fixed registry bootstrap is the only reflective operation. Component construction and
 * lifecycle dispatch use generated direct-constructor bytecode.</p>
 */
public final class PluginComponentManager {
    public static final String GENERATED_REGISTRY_CLASS =
            "dev.x2c.generated.plugin.ComponentRegistry";
    private static final Object INSTALL_LOCK = new Object();
    private static final Set<String> INSTALLED_PLUGIN_IDS = new HashSet<String>();
    private static final Set<String> INSTALLING_PLUGIN_IDS = new HashSet<String>();

    private PluginComponentManager() {}

    /**
     * Low-level entry for hosts that manage delivery themselves (main thread). Whether it succeeds
     * depends on the delivered plugin, hence the checked exception; nothing stays installed then.
     */
    public static PluginComponentRegistry loadAndInstall(
            Context context, ClassLoader pluginClassLoader) throws PluginException {
        try {
            PluginComponentRegistry registry = instantiate(pluginClassLoader);
            installStrict(context, pluginClassLoader, registry);
            return registry;
        } catch (RuntimeException | Error failure) {
            throw loadFailed(failure);
        }
    }

    /** Like {@link #loadAndInstall} for an already constructed registry. */
    public static void install(
            Context context, ClassLoader pluginClassLoader, PluginComponentRegistry registry)
            throws PluginException {
        try {
            installStrict(context, pluginClassLoader, registry);
        } catch (RuntimeException | Error failure) {
            throw loadFailed(failure);
        }
    }

    private static PluginException loadFailed(Throwable failure) {
        PluginException error = new PluginException(ErrorCodes.LOAD_FAILED,
                "Cannot install plugin components: " + failure, failure);
        X2cMonitor.report(X2cEvent.builder("x2c.plugin.load")
                .failure(ErrorCodes.LOAD_FAILED, error)
                .attribute("step", "components"));
        return error;
    }

    /** Constructs the generated registry without installing anything. */
    static PluginComponentRegistry instantiate(ClassLoader pluginClassLoader) {
        Objects.requireNonNull(pluginClassLoader, "pluginClassLoader");
        try {
            Class<?> type = pluginClassLoader.loadClass(GENERATED_REGISTRY_CLASS);
            if (!PluginComponentRegistry.class.isAssignableFrom(type)) {
                throw new IllegalStateException(
                        "Generated registry uses a private or incompatible runtime copy: " + type);
            }
            Constructor<?> constructor = type.getConstructor();
            return (PluginComponentRegistry) constructor.newInstance();
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException(
                    "Plugin component registry is missing; apply dev.x2c.activity-plugin", error);
        } catch (NoSuchMethodException | InstantiationException | IllegalAccessException error) {
            throw new IllegalStateException("Cannot construct generated plugin component registry", error);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException(
                    "Plugin component registry constructor failed", error.getCause());
        }
    }

    static void installStrict(
            Context context,
            ClassLoader pluginClassLoader,
            PluginComponentRegistry registry) {
        Objects.requireNonNull(context, "context");
        PluginActivityInfo[] activities = validate(pluginClassLoader, registry);
        String pluginId = registry.pluginId();
        dev.x2c.runtime.X2C.requireInitialized(context);
        dev.x2c.runtime.X2C.registerPluginClassLoader(pluginClassLoader);
        if (!dev.x2c.runtime.X2C.isPlugin(registry.getClass())) {
            throw new IllegalStateException("The plugin ClassLoader does not share the host runtime");
        }

        synchronized (INSTALL_LOCK) {
            if (INSTALLED_PLUGIN_IDS.contains(pluginId)
                    || INSTALLING_PLUGIN_IDS.contains(pluginId)) {
                throw new IllegalStateException(
                        "Plugin ID is already installed for this process: " + pluginId);
            }
            INSTALLING_PLUGIN_IDS.add(pluginId);
            boolean activityInstalled = false;
            boolean serviceInstalled = false;
            boolean receiverInstalled = false;
            try {
                PluginActivityManager.installActivities(
                        pluginClassLoader, registry, activities);
                activityInstalled = true;
                PluginServiceManager.install(registry);
                serviceInstalled = true;
                PluginReceiverManager.install(registry);
                receiverInstalled = true;
                PluginProviderManager.install(context, pluginClassLoader, registry);
                INSTALLED_PLUGIN_IDS.add(pluginId);
            } catch (RuntimeException | Error failure) {
                if (receiverInstalled) PluginReceiverManager.uninstall(pluginId);
                if (serviceInstalled) PluginServiceManager.uninstall(pluginId);
                if (activityInstalled) PluginActivityManager.uninstallActivities(pluginId);
                throw failure;
            } finally {
                INSTALLING_PLUGIN_IDS.remove(pluginId);
            }
        }
    }

    /**
     * Side-effect-free checks run before anything is registered: ClassLoader identity, runtime ABI,
     * plugin ID, Activity metadata and host-owned themes.
     */
    static PluginActivityInfo[] validate(
            ClassLoader pluginClassLoader, PluginComponentRegistry registry) {
        Objects.requireNonNull(pluginClassLoader, "pluginClassLoader");
        Objects.requireNonNull(registry, "registry");
        if (registry.getClass().getClassLoader() != pluginClassLoader) {
            throw new IllegalArgumentException(
                    "Registry was not loaded by the supplied plugin ClassLoader");
        }
        int runtimeAbi = registry.runtimeAbiVersion();
        if (runtimeAbi != PluginComponentRegistry.CURRENT_RUNTIME_ABI) {
            throw new IllegalStateException(
                    "Plugin component runtime ABI mismatch: host="
                            + PluginComponentRegistry.CURRENT_RUNTIME_ABI
                            + ", plugin=" + runtimeAbi);
        }
        requirePluginId(registry.pluginId());
        PluginActivityInfo[] activities = PluginActivityManager.validateActivities(registry);
        PluginThemeRegistry.offerBuiltInStyles(
                R.style.X2cPluginContainer_Opaque, R.style.X2cPluginContainer_Translucent);
        for (PluginActivityInfo activity : activities) {
            PluginThemeRegistry.validateActivityTheme(
                    activity.themeKey,
                    activity.className,
                    PluginActivityManager.isTranslucent(activity.windowProfile));
        }
        return activities;
    }

    /**
     * Dynamic component teardown is intentionally unsupported.
     *
     * <p>The runtime cannot prove that every framework-owned Activity, pending broadcast,
     * ContentProvider call, and Service start/bind transition has quiesced. Removing only the
     * registries could therefore strand a live container or dispatch into the wrong ClassLoader.
     * Install an upgraded plugin in a fresh application process instead. The call is reported and
     * has no effect.</p>
     */
    @Deprecated
    public static void uninstall(String pluginId) {
        X2cSafety.misuse("PluginComponentManager.uninstall",
                "Hot uninstall is unsafe and unsupported; restart the application process before "
                        + "replacing plugin " + pluginId);
    }

    private static String requirePluginId(String pluginId) {
        if (pluginId == null || pluginId.trim().isEmpty()) {
            throw new IllegalArgumentException("pluginId must not be blank");
        }
        return pluginId;
    }
}
