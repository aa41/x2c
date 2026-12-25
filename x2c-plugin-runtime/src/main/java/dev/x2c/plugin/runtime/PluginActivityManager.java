package dev.x2c.plugin.runtime;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import dev.x2c.plugin.api.PluginActivityInfo;
import dev.x2c.plugin.api.PluginActivityRegistry;
import dev.x2c.plugin.api.PluginLaunchMode;
import dev.x2c.plugin.api.PluginWindowProfile;
import dev.x2c.runtime.PluginThemeRegistry;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Host-owned registry, container allocator, and Activity launch entry point. */
public final class PluginActivityManager {
    static {
        DeliveredPluginRoutes.register();
    }

    static final String EXTRA_PLUGIN_ID = "dev.x2c.plugin.extra.PLUGIN_ID";
    static final String EXTRA_TARGET_ACTIVITY = "dev.x2c.plugin.extra.TARGET_ACTIVITY";
    static final String EXTRA_PLUGIN_INTENT = "dev.x2c.plugin.extra.PLUGIN_INTENT";
    /**
     * Plugin state is nested in its own Bundle. The framework unparcels the outer saved state
     * with the host ClassLoader before the container runs (eagerly below API 33, and with a
     * captured loader for lazy values on API 33+), so plugin Parcelables must live in a
     * still-parcelled child Bundle whose ClassLoader is set before first access.
     */
    static final String STATE_PLUGIN = "dev.x2c.plugin.state.PLUGIN";
    /** Plugin versionCode that wrote {@link #STATE_PLUGIN}; 0 when the host manages delivery. */
    static final String STATE_VERSION = "dev.x2c.plugin.state.VERSION";
    private static final int SLOTS_PER_LAUNCH_MODE = 8;
    private static final Object LOCK = new Object();
    private static final Map<String, InstalledPlugin> PLUGINS =
            new HashMap<String, InstalledPlugin>();
    private static final PluginSlotAllocator SLOTS =
            new PluginSlotAllocator(SLOTS_PER_LAUNCH_MODE);

    private PluginActivityManager() {}

    static void installActivities(
            ClassLoader pluginClassLoader,
            PluginActivityRegistry registry,
            PluginActivityInfo[] activities) {
        Objects.requireNonNull(pluginClassLoader, "pluginClassLoader");
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(activities, "activities");
        String pluginId = requireText(registry.pluginId(), "pluginId");
        if (registry.getClass().getClassLoader() != pluginClassLoader) {
            throw new IllegalArgumentException("Registry was not loaded by the supplied plugin ClassLoader");
        }
        synchronized (LOCK) {
            InstalledPlugin previous = PLUGINS.get(pluginId);
            if (previous != null) {
                if (previous.classLoader == pluginClassLoader && previous.registry == registry) return;
                throw new IllegalStateException("Plugin ID is already installed: " + pluginId);
            }
            PLUGINS.put(pluginId, new InstalledPlugin(
                    pluginClassLoader, registry, activities));
        }
    }

    static PluginActivityInfo[] validateActivities(PluginActivityRegistry registry) {
        Objects.requireNonNull(registry, "registry");
        PluginActivityInfo[] activities = Objects.requireNonNull(
                registry.activities(), "Plugin Activity registry returned null activities");
        Set<String> names = new HashSet<String>();
        Set<String> routes = new HashSet<String>();
        boolean hasEntry = false;
        for (PluginActivityInfo activity : activities) {
            if (activity == null) {
                throw new IllegalStateException("Plugin Activity registry contains null metadata");
            }
            String className = requireText(activity.className, "Activity className");
            Objects.requireNonNull(activity.launchMode, "Activity launchMode");
            Objects.requireNonNull(activity.windowProfile, "Activity windowProfile");
            if (!activity.themeKey.isEmpty()) {
                PluginThemeRegistry.validateThemeKey(activity.themeKey);
            }
            if (!activity.route.isEmpty() && !routes.add(activity.route)) {
                throw new IllegalStateException(
                        "Plugin Activity registry contains duplicate route: " + activity.route);
            }
            if (activity.entry) {
                if (hasEntry) {
                    throw new IllegalStateException(
                            "Plugin Activity registry declares more than one entry Activity");
                }
                hasEntry = true;
            }
            if (!names.add(className)) {
                throw new IllegalStateException(
                        "Plugin Activity registry contains duplicate metadata: " + className);
            }
            if (!registry.contains(className)) {
                throw new IllegalStateException(
                        "Plugin Activity registry does not contain enumerated Activity: "
                                + className);
            }
            PluginActivityInfo lookup = Objects.requireNonNull(
                    registry.info(className), "Plugin Activity registry returned null info");
            if (!className.equals(lookup.className)
                    || activity.launchMode != lookup.launchMode
                    || !activity.themeKey.equals(lookup.themeKey)
                    || activity.windowProfile != lookup.windowProfile
                    || activity.configChanges != lookup.configChanges
                    || !activity.route.equals(lookup.route)
                    || activity.entry != lookup.entry) {
                throw new IllegalStateException(
                        "Plugin Activity registry returned inconsistent metadata for "
                                + className);
            }
        }
        return activities.clone();
    }

    /** Plugin ID carried by a container Intent, for diagnostics only. */
    static String pluginIdOrNull(Intent containerIntent) {
        return extraOrNull(containerIntent, EXTRA_PLUGIN_ID);
    }

    /** Activity class carried by a container Intent, or null. */
    static String targetOrNull(Intent containerIntent) {
        return extraOrNull(containerIntent, EXTRA_TARGET_ACTIVITY);
    }

    private static String extraOrNull(Intent intent, String name) {
        try {
            return intent == null ? null : intent.getStringExtra(name);
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    static void uninstallActivities(String pluginId) {
        requireText(pluginId, "pluginId");
        synchronized (LOCK) {
            PLUGINS.remove(pluginId);
            SLOTS.removePlugin(pluginId);
        }
    }

    /**
     * Starts an installed plugin Activity. Whether a delivered plugin is installed and still declares
     * the page depends on the server configuration, so a page that cannot be opened is reported as
     * {@code x2c.plugin.activity} / {@code COMPONENT_UNAVAILABLE} instead of throwing. Use
     * {@link X2cRouter} when the caller needs the result.
     */
    @SuppressLint("IntentWithNullActionLaunch") // This is payload data, not the launched Intent.
    public static void startActivity(
            Context context, String pluginId, String activityClassName) {
        startActivity(context, pluginId, activityClassName, new Intent(), null);
    }

    public static void startActivity(
            Context context,
            String pluginId,
            String activityClassName,
            Intent pluginIntent,
            Bundle options) {
        try {
            launch(context, pluginId, activityClassName, pluginIntent, options);
        } catch (RuntimeException unavailable) {
            RuntimeReports.componentUnavailable("activity", context, pluginId, unavailable);
        }
    }

    /** {@link #startActivity} for callers that handle the failure themselves. */
    static void launch(
            Context context,
            String pluginId,
            String activityClassName,
            Intent pluginIntent,
            Bundle options) {
        Context launcher = launchContext(context);
        Intent containerIntent = containerIntent(
                launcher, pluginId, activityClassName, pluginIntent);
        if (!(launcher instanceof Activity)) {
            containerIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        launcher.startActivity(containerIntent, options);
    }

    /** Starts any installed plugin Activity and forwards its result to the host or plugin caller. */
    public static void startActivityForResult(
            Activity source,
            String pluginId,
            String activityClassName,
            Intent pluginIntent,
            int requestCode,
            Bundle options) {
        try {
            launchForResult(
                    source, pluginId, activityClassName, pluginIntent, requestCode, options);
        } catch (RuntimeException unavailable) {
            RuntimeReports.componentUnavailable("activity", source, pluginId, unavailable);
        }
    }

    static void launchForResult(
            Activity source,
            String pluginId,
            String activityClassName,
            Intent pluginIntent,
            int requestCode,
            Bundle options) {
        Objects.requireNonNull(source, "source");
        Activity launcher = source instanceof PluginActivity
                ? ((PluginActivity) source).requireContainer() : source;
        Intent containerIntent = containerIntent(
                launcher, pluginId, activityClassName, pluginIntent);
        launcher.startActivityForResult(containerIntent, requestCode, options);
    }

    static void startFromPlugin(PluginActivity source, Intent intent, Bundle options) {
        String target = pluginTarget(source, intent);
        if (target == null) {
            source.requireContainer().startActivity(intent, options);
        } else {
            startActivity(source.requireContainer(), source.getPluginId(), target, intent, options);
        }
    }

    static void startFromPluginForResult(
            PluginActivity source, Intent intent, int requestCode, Bundle options) {
        String target = pluginTarget(source, intent);
        if (target == null) {
            source.requireContainer().startActivityForResult(intent, requestCode, options);
            return;
        }
        startActivityForResult(
                source, source.getPluginId(), target, intent, requestCode, options);
    }

    /**
     * Replaces Intents that target Activities of {@code pluginId} with container Intents; every other
     * Intent is kept. Returns null (reported) when a target cannot be routed.
     */
    static Intent[] routeActivities(Context launcher, String pluginId, Intent[] intents) {
        Objects.requireNonNull(intents, "intents");
        Intent[] routed = new Intent[intents.length];
        try {
            for (int index = 0; index < intents.length; index++) {
                String target = targetForPlugin(pluginId, intents[index]);
                routed[index] = target == null ? intents[index]
                        : containerIntent(launcher, pluginId, target, intents[index]);
                if (index == 0 && target != null && !(launcher instanceof Activity)) {
                    routed[index].addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                }
            }
            return routed;
        } catch (RuntimeException unavailable) {
            RuntimeReports.componentUnavailable("activity", launcher, pluginId, unavailable);
            return null;
        }
    }

    static PluginActivity createDelegate(PluginContainerActivity container, Intent containerIntent) {
        String pluginId = requireExtra(containerIntent, EXTRA_PLUGIN_ID);
        String target = requireExtra(containerIntent, EXTRA_TARGET_ACTIVITY);
        Intent pluginIntent = requirePluginIntent(containerIntent);
        InstalledPlugin installed = requirePlugin(pluginId);
        PluginActivityInfo info = installed.requireInfo(target);
        Activity raw = installed.registry.create(target);
        if (!(raw instanceof PluginActivity)) {
            throw new IllegalStateException(
                    "Activity was not transformed to PluginActivity: " + raw.getClass().getName());
        }
        PluginActivity activity = (PluginActivity) raw;
        activity.attachPlugin(container, pluginId, target, pluginIntent);
        container.setPluginConfigChanges(info.configChanges);
        claimContainer(container, pluginId, info);
        return activity;
    }

    /**
     * A container recreated by the framework (rotation, back navigation after process death)
     * owns its manifest slot. Re-claiming it keeps later launches of other plugin Activities
     * from being routed into this reused singleTop/singleTask/singleInstance instance.
     */
    private static void claimContainer(
            PluginContainerActivity container, String pluginId, PluginActivityInfo info) {
        PluginContainerPool.Location location = PluginContainerPool.locate(container.getClass());
        if (location != null) {
            container.slotCounted = true;
            SLOTS.containerCreated(location.family, location.mode, location.slot);
        }
        if (location == null
                || location.mode == PluginLaunchMode.STANDARD
                || location.mode != info.launchMode
                || location.family != family(info)) {
            return;
        }
        ensureSlotStore(container);
        SLOTS.claim(pluginId, info.className, location.family, location.mode, location.slot);
    }

    /** Called from every container's onDestroy; a finishing instance also gives up its slot. */
    static void containerDestroyed(PluginContainerActivity container, Intent containerIntent) {
        PluginContainerPool.Location location = PluginContainerPool.locate(container.getClass());
        if (location == null) return;
        if (container.slotCounted) {
            container.slotCounted = false;
            SLOTS.containerDestroyed(location.family, location.mode, location.slot);
        }
        // Only single-instance modes have exact ownership.
        if (!container.isFinishing() || !PluginSlotAllocator.isPersisted(location.mode)) return;
        String pluginId = extraOrNull(containerIntent, EXTRA_PLUGIN_ID);
        String target = extraOrNull(containerIntent, EXTRA_TARGET_ACTIVITY);
        if (pluginId == null || target == null) return;
        ensureSlotStore(container);
        SLOTS.release(pluginId, target, location.family, location.mode, location.slot);
    }

    /** True when a reused container received an Intent for the delegate it already hosts. */
    static boolean targetsDelegate(PluginActivity current, Intent containerIntent) {
        return current.getPluginId().equals(containerIntent.getStringExtra(EXTRA_PLUGIN_ID))
                && current.pluginTargetClassName().equals(
                        containerIntent.getStringExtra(EXTRA_TARGET_ACTIVITY));
    }

    /**
     * The framework delivered another plugin Activity's Intent to a reused container. Pin the
     * slot to the hosted delegate (evicting the stale assignment) and relaunch the intended
     * target, which then receives a container of its own.
     */
    static void redirectMisroutedIntent(
            PluginContainerActivity container, PluginActivity current, Intent containerIntent) {
        String pluginId = requireExtra(containerIntent, EXTRA_PLUGIN_ID);
        String target = requireExtra(containerIntent, EXTRA_TARGET_ACTIVITY);
        PluginActivityInfo hosted = requirePlugin(current.getPluginId())
                .requireInfo(current.pluginTargetClassName());
        PluginContainerPool.Location location = PluginContainerPool.locate(container.getClass());
        if (location == null) {
            throw new IllegalStateException("Unknown plugin container: " + container.getClass());
        }
        ensureSlotStore(container);
        SLOTS.claim(current.getPluginId(), hosted.className,
                location.family, location.mode, location.slot);
        Intent relaunch = containerIntent(
                container, pluginId, target, requirePluginIntent(containerIntent));
        if (relaunch.getComponent() != null
                && container.getClass().getName().equals(relaunch.getComponent().getClassName())) {
            throw new IllegalStateException(
                    "Plugin Activity slot redirect resolved to the same container: " + target);
        }
        container.startActivity(relaunch);
    }

    /**
     * Extracts the plugin-owned saved state and binds it to the plugin ClassLoader. State written by
     * another plugin version is dropped: its Parcelables and View hierarchy may no longer exist, and
     * reading them would crash the page again on every restore.
     */
    static Bundle pluginState(
            Bundle containerState, ClassLoader pluginClassLoader, long versionCode) {
        if (containerState == null
                || containerState.getLong(STATE_VERSION, versionCode) != versionCode) {
            return null;
        }
        Bundle nested = containerState.getBundle(STATE_PLUGIN);
        Bundle state = nested == null ? containerState : nested;
        state.setClassLoader(pluginClassLoader);
        return state;
    }

    private static void ensureSlotStore(Context context) {
        if (SLOTS.hasStore()) return;
        SLOTS.attachStore(new PluginSlotPreferences(context));
    }

    static int resolveActivityTheme(Intent containerIntent, boolean translucentContainer) {
        String pluginId = requireExtra(containerIntent, EXTRA_PLUGIN_ID);
        String target = requireExtra(containerIntent, EXTRA_TARGET_ACTIVITY);
        PluginActivityInfo info = requirePlugin(pluginId).requireInfo(target);
        boolean translucentActivity = isTranslucent(info.windowProfile);
        if (translucentActivity != translucentContainer) {
            throw new IllegalStateException(
                    "Plugin Activity Window profile does not match its allocated host container: "
                            + info.className + " declares " + info.windowProfile);
        }
        return PluginThemeRegistry.resolveActivityTheme(
                info.themeKey, info.className, translucentActivity);
    }

    static Intent requirePluginIntent(Intent containerIntent) {
        Intent pluginIntent = containerIntent.getParcelableExtra(EXTRA_PLUGIN_INTENT);
        if (pluginIntent == null) return new Intent();
        // The nested extras are still parcelled; without the plugin loader they would be
        // unparcelled with the boot ClassLoader and plugin Parcelables would fail to load.
        ClassLoader loader = pluginClassLoader(containerIntent.getStringExtra(EXTRA_PLUGIN_ID));
        if (loader != null) pluginIntent.setExtrasClassLoader(loader);
        return pluginIntent;
    }

    private static ClassLoader pluginClassLoader(String pluginId) {
        if (pluginId == null) return null;
        synchronized (LOCK) {
            InstalledPlugin installed = PLUGINS.get(pluginId);
            return installed == null ? null : installed.classLoader;
        }
    }

    private static Intent containerIntent(
            Context context, String pluginId, String target, Intent pluginIntent) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(pluginIntent, "pluginIntent");
        ensureSlotStore(context);
        InstalledPlugin installed = requirePlugin(requireText(pluginId, "pluginId"));
        PluginActivityInfo info = installed.requireInfo(
                requireText(target, "activityClassName"));
        Class<? extends PluginContainerActivity> container = allocateContainer(
                pluginId, target, family(info), info.launchMode);
        Intent result = new Intent(context, container);
        result.setFlags(pluginIntent.getFlags());
        result.putExtra(EXTRA_PLUGIN_ID, pluginId);
        result.putExtra(EXTRA_TARGET_ACTIVITY, target);
        result.putExtra(EXTRA_PLUGIN_INTENT, new Intent(pluginIntent));
        return result;
    }

    private static Context launchContext(Context context) {
        Objects.requireNonNull(context, "context");
        return context instanceof PluginActivity
                ? ((PluginActivity) context).requireContainer() : context;
    }

    private static String pluginTarget(PluginActivity source, Intent intent) {
        return targetForPlugin(source.getPluginId(), intent);
    }

    static String targetForPlugin(String pluginId, Intent intent) {
        Objects.requireNonNull(intent, "intent");
        ComponentName component = intent.getComponent();
        if (component == null) return null;
        String target = component.getClassName();
        InstalledPlugin installed;
        synchronized (LOCK) {
            installed = PLUGINS.get(pluginId);
        }
        // Threads of a plugin whose installation failed can still hold its Context. Treat their
        // explicit launches as plugin launches, which are reported instead of thrown.
        return installed == null || installed.activities.containsKey(target) ? target : null;
    }

    private static InstalledPlugin requirePlugin(String pluginId) {
        synchronized (LOCK) {
            InstalledPlugin installed = PLUGINS.get(pluginId);
            if (installed == null) {
                throw new IllegalStateException("Plugin is not installed: " + pluginId);
            }
            return installed;
        }
    }

    private static Class<? extends PluginContainerActivity> allocateContainer(
            String pluginId,
            String target,
            ContainerFamily family,
            PluginLaunchMode mode) {
        int slot = SLOTS.allocate(pluginId, target, family, mode);
        if (slot == PluginSlotAllocator.NO_SLOT) {
            // Open the page without its singleTask/singleInstance semantics rather than not at all.
            RuntimeReports.contained("x2c.plugin.container.slots",
                    dev.x2c.runtime.X2cEvent.ErrorCodes.CONTAINER_POOL_EXHAUSTED, pluginId,
                    new IllegalStateException("Every " + family + ' ' + mode
                            + " container is in use; " + target + " opens as STANDARD"),
                    null);
            mode = PluginLaunchMode.STANDARD;
            slot = SLOTS.allocate(pluginId, target, family, mode);
        }
        return PluginContainerPool.container(family, mode, slot);
    }

    static ContainerFamily family(PluginActivityInfo info) {
        return ContainerFamily.of(info.windowProfile, info.configChanges);
    }

    static boolean isTranslucent(PluginWindowProfile profile) {
        return profile == PluginWindowProfile.TRANSLUCENT;
    }

    private static String requireExtra(Intent intent, String name) {
        return requireText(intent.getStringExtra(name), name);
    }

    private static String requireText(String value, String label) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
        return value;
    }

    /** True when the plugin's components are installed in this process. */
    static boolean isInstalled(String pluginId) {
        synchronized (LOCK) {
            return PLUGINS.containsKey(pluginId);
        }
    }

    /**
     * Activity class for a normalized route path ("" selects the entry Activity), or null when the
     * installed plugin declares no such route.
     */
    static String resolveRoute(String pluginId, String path) {
        InstalledPlugin installed = requirePlugin(pluginId);
        return path.isEmpty() ? installed.entryClassName : installed.routes.get(path);
    }

    private static final class InstalledPlugin {
        final ClassLoader classLoader;
        final PluginActivityRegistry registry;
        final Map<String, PluginActivityInfo> activities;
        final Map<String, String> routes;
        final String entryClassName;

        InstalledPlugin(
                ClassLoader classLoader,
                PluginActivityRegistry registry,
                PluginActivityInfo[] activityInfos) {
            this.classLoader = classLoader;
            this.registry = registry;
            Map<String, PluginActivityInfo> byName =
                    new LinkedHashMap<String, PluginActivityInfo>();
            Map<String, String> byRoute = new LinkedHashMap<String, String>();
            String entry = null;
            for (PluginActivityInfo activity : activityInfos) {
                byName.put(activity.className, activity);
                if (!activity.route.isEmpty()) byRoute.put(activity.route, activity.className);
                if (activity.entry) entry = activity.className;
            }
            this.activities = Collections.unmodifiableMap(byName);
            this.routes = Collections.unmodifiableMap(byRoute);
            this.entryClassName = entry;
        }

        PluginActivityInfo requireInfo(String className) {
            PluginActivityInfo info = activities.get(className);
            if (info == null) {
                throw new IllegalArgumentException(
                        "Unknown plugin Activity: " + className);
            }
            return info;
        }
    }
}
