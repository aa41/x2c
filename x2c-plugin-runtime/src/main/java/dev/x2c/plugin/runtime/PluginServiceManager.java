package dev.x2c.plugin.runtime;

import android.annotation.TargetApi;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.IBinder;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import dev.x2c.plugin.api.PluginComponentRegistry;
import dev.x2c.runtime.X2cSafety;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;

/** Routes started and bound Services through a fixed host manifest pool. */
public final class PluginServiceManager {
    static final String EXTRA_PLUGIN_ID = "dev.x2c.plugin.service.PLUGIN_ID";
    static final String EXTRA_TARGET_SERVICE = "dev.x2c.plugin.service.TARGET";
    static final String EXTRA_PLUGIN_INTENT = "dev.x2c.plugin.service.INTENT";
    /** Set on starts for which the system demands Service.startForeground(). */
    static final String EXTRA_FOREGROUND = "dev.x2c.plugin.service.FOREGROUND";
    private static final Object LOCK = new Object();
    private static final Map<String, PluginComponentRegistry> PLUGINS =
            new HashMap<String, PluginComponentRegistry>();
    private static final Map<ServiceConnection, RoutedConnection> CONNECTIONS =
            new IdentityHashMap<ServiceConnection, RoutedConnection>();
    /**
     * Connections whose bind returned false. Android asks callers to unbind them as well, so that
     * call must stay legal, but nothing is registered and callers that never unbind must not leak.
     */
    private static final Set<ServiceConnection> REFUSED_CONNECTIONS =
            Collections.newSetFromMap(new WeakHashMap<ServiceConnection, Boolean>());
    @SuppressWarnings("unchecked")
    private static final Class<? extends PluginContainerService>[] CONTAINERS = new Class[] {
            PluginContainerServices.Slot0.class,
            PluginContainerServices.Slot1.class,
            PluginContainerServices.Slot2.class,
            PluginContainerServices.Slot3.class,
            PluginContainerServices.Slot4.class,
            PluginContainerServices.Slot5.class,
            PluginContainerServices.Slot6.class,
            PluginContainerServices.Slot7.class
    };
    private static final PluginServiceSlots SLOTS = new PluginServiceSlots(CONTAINERS.length);

    private PluginServiceManager() {}

    static void install(PluginComponentRegistry registry) {
        synchronized (LOCK) {
            PluginComponentRegistry previous = PLUGINS.get(registry.pluginId());
            if (previous != null && previous != registry) {
                throw new IllegalStateException(
                        "Plugin Services are already installed: " + registry.pluginId());
            }
            PLUGINS.put(registry.pluginId(), registry);
        }
    }

    static void uninstall(String pluginId) {
        synchronized (LOCK) {
            PLUGINS.remove(pluginId);
        }
        SLOTS.removePlugin(pluginId);
    }

    // The entry points below are called by plugin code and by hosts that cannot know whether a
    // delivered plugin is installed. A Service that cannot be served is reported and answered like
    // a missing native Service (null/false); exceptions of the system call itself propagate.

    public static ComponentName startService(
            Context context, String pluginId, String serviceClassName, Intent pluginIntent) {
        return start(context, pluginId, serviceClassName, pluginIntent, false);
    }

    public static ComponentName startForegroundService(
            Context context, String pluginId, String serviceClassName, Intent pluginIntent) {
        return start(context, pluginId, serviceClassName, pluginIntent, true);
    }

    public static boolean stopService(
            Context context, String pluginId, String serviceClassName) {
        if (context == null) {
            X2cSafety.misuse("PluginServiceManager.stopService", "context is null");
            return false;
        }
        int slot = pluginId == null || serviceClassName == null ? PluginServiceSlots.NO_SLOT
                : SLOTS.find(key(pluginId, serviceClassName));
        // A Service that was never started or bound has no container to stop.
        return slot != PluginServiceSlots.NO_SLOT
                && context.stopService(new Intent(context, CONTAINERS[slot]));
    }

    public static boolean bindService(
            Context context,
            String pluginId,
            String serviceClassName,
            Intent pluginIntent,
            ServiceConnection connection,
            int flags) {
        return bindService(
                context, pluginId, serviceClassName, pluginIntent, connection, flags, null);
    }

    /** {@code executor} selects the callback thread as in Context (API 29+), or null. */
    static boolean bindService(
            Context context,
            String pluginId,
            String serviceClassName,
            Intent pluginIntent,
            ServiceConnection connection,
            final int flags,
            final Executor executor) {
        return bindService(context, pluginId, serviceClassName, pluginIntent, connection,
                new Binding() {
                    @Override public boolean bind(
                            Context host, Intent routed, ServiceConnection wrapper) {
                        return executor == null ? host.bindService(routed, wrapper, flags)
                                : bindWithExecutor(host, routed, flags, executor, wrapper);
                    }
                });
    }

    /** The Context.bindService overload that performs a routed bind. */
    interface Binding {
        boolean bind(Context context, Intent routed, ServiceConnection connection);
    }

    static boolean bindService(
            Context context,
            String pluginId,
            String serviceClassName,
            Intent pluginIntent,
            ServiceConnection connection,
            Binding binding) {
        if (context == null || connection == null) {
            X2cSafety.misuse("PluginServiceManager.bindService", "context or connection is null");
            return false;
        }
        if (pluginIntent == null) pluginIntent = new Intent();
        int slot = isAvailable(pluginId, serviceClassName)
                ? SLOTS.acquireForBind(key(pluginId, serviceClassName))
                : PluginServiceSlots.NO_SLOT;
        if (slot == PluginServiceSlots.NO_SLOT) {
            reportUnavailable(context, pluginId, serviceClassName);
            refused(connection);
            return false;
        }
        RoutedConnection wrapper;
        boolean reused;
        synchronized (LOCK) {
            // Like the framework, one connection may be bound repeatedly or to several Services;
            // a single unbind releases all of them.
            wrapper = CONNECTIONS.get(connection);
            reused = wrapper != null;
            if (!reused) {
                wrapper = new RoutedConnection(connection, context.getPackageName());
                CONNECTIONS.put(connection, wrapper);
            }
            REFUSED_CONNECTIONS.remove(connection);
            wrapper.add(slot, serviceClassName);
        }
        Intent routed = containerIntent(context, slot, pluginId, serviceClassName, pluginIntent);
        boolean bound = false;
        try {
            bound = binding.bind(context, routed, wrapper);
            return bound;
        } finally {
            if (!bound) {
                synchronized (LOCK) {
                    wrapper.remove(slot);
                    if (!reused) CONNECTIONS.remove(connection);
                }
                SLOTS.unbound(slot);
                if (!reused) {
                    refused(connection);
                    try {
                        context.unbindService(wrapper);
                    } catch (IllegalArgumentException notRegistered) {
                        // The system call failed before it registered the connection.
                    }
                }
            }
        }
    }

    @TargetApi(29)
    private static boolean bindWithExecutor(
            Context context, Intent routed, int flags, Executor executor,
            ServiceConnection connection) {
        return context.bindService(routed, flags, executor, connection);
    }

    private static void refused(ServiceConnection connection) {
        synchronized (LOCK) {
            if (!CONNECTIONS.containsKey(connection)) REFUSED_CONNECTIONS.add(connection);
        }
    }

    public static void unbindService(Context context, ServiceConnection connection) {
        if (context == null || connection == null || !unbindIfPlugin(context, connection)) {
            X2cSafety.misuse("PluginServiceManager.unbindService",
                    "ServiceConnection is not bound to a plugin Service");
        }
    }

    static ComponentName startFromPlugin(
            PluginService source, Intent intent, boolean foreground) {
        String target = target(source.getPluginId(), intent);
        if (target == null) {
            return foreground && Build.VERSION.SDK_INT >= 26
                    ? source.requireContainer().startForegroundService(intent)
                    : source.requireContainer().startService(intent);
        }
        return start(source.requireContainer(), source.getPluginId(), target, intent, foreground);
    }

    static boolean stopFromPlugin(PluginService source, Intent intent) {
        String target = target(source.getPluginId(), intent);
        if (target == null) return source.requireContainer().stopService(intent);
        return stopService(source.requireContainer(), source.getPluginId(), target);
    }

    static boolean bindFromPlugin(
            PluginService source, Intent intent, ServiceConnection connection, int flags) {
        String target = target(source.getPluginId(), intent);
        if (target == null) return source.requireContainer().bindService(intent, connection, flags);
        return bindService(
                source.requireContainer(), source.getPluginId(), target, intent, connection, flags);
    }

    static boolean unbindFromPlugin(PluginService source, ServiceConnection connection) {
        return unbindIfPlugin(source.requireContainer(), connection);
    }

    static boolean unbindIfPlugin(Context context, ServiceConnection connection) {
        RoutedConnection wrapper;
        synchronized (LOCK) {
            if (REFUSED_CONNECTIONS.remove(connection)) return true;
            wrapper = CONNECTIONS.remove(connection);
        }
        if (wrapper == null) return false;
        try {
            context.unbindService(wrapper);
        } finally {
            wrapper.releaseSlots();
        }
        return true;
    }

    static PluginService createDelegate(PluginContainerService container) {
        int slot = slotOf(container);
        String owner = slot == PluginServiceSlots.NO_SLOT ? null : SLOTS.created(slot);
        if (owner == null) {
            throw new IllegalStateException(
                    "Plugin Service route is unavailable. Sticky restart and direct container "
                            + "startup are intentionally unsupported: " + container.getClass().getName());
        }
        String pluginId = owner.substring(0, owner.lastIndexOf('/'));
        String target = owner.substring(owner.lastIndexOf('/') + 1);
        PluginComponentRegistry registry = registry(pluginId);
        Service raw = registry.createService(target);
        if (!(raw instanceof PluginService)) {
            throw new IllegalStateException(
                    "Service was not transformed to PluginService: " + raw.getClass().getName());
        }
        PluginService service = (PluginService) raw;
        service.attachPlugin(container, pluginId, target);
        return service;
    }

    static void startDelivered(PluginContainerService container) {
        int slot = slotOf(container);
        if (slot != PluginServiceSlots.NO_SLOT) SLOTS.startSettled(slot);
    }

    static void containerDestroyed(PluginContainerService container) {
        int slot = slotOf(container);
        if (slot != PluginServiceSlots.NO_SLOT) SLOTS.destroyed(slot);
    }

    private static int slotOf(PluginContainerService container) {
        for (int slot = 0; slot < CONTAINERS.length; slot++) {
            if (CONTAINERS[slot] == container.getClass()) return slot;
        }
        return PluginServiceSlots.NO_SLOT;
    }

    static void verifyTarget(PluginService service, Intent containerIntent) {
        String pluginId = required(containerIntent, EXTRA_PLUGIN_ID);
        String target = required(containerIntent, EXTRA_TARGET_SERVICE);
        if (!pluginId.equals(service.getPluginId())
                || !target.equals(service.getPluginServiceClassName())) {
            throw new IllegalStateException("A plugin Service container was reused for another target");
        }
    }

    static Intent requirePluginIntent(Intent containerIntent) {
        if (containerIntent == null) return new Intent();
        Intent result = containerIntent.getParcelableExtra(EXTRA_PLUGIN_INTENT);
        if (result == null) return new Intent();
        // Nested extras are still parcelled; bind them to the plugin loader before first access
        // so plugin Parcelables resolve instead of failing against the boot ClassLoader.
        String pluginId = containerIntent.getStringExtra(EXTRA_PLUGIN_ID);
        PluginComponentRegistry registry;
        synchronized (LOCK) {
            registry = pluginId == null ? null : PLUGINS.get(pluginId);
        }
        if (registry != null) result.setExtrasClassLoader(registry.getClass().getClassLoader());
        return result;
    }

    private static ComponentName start(
            Context context,
            String pluginId,
            String serviceClassName,
            Intent pluginIntent,
            boolean foreground) {
        if (context == null) {
            X2cSafety.misuse("PluginServiceManager.startService", "context is null");
            return null;
        }
        if (pluginIntent == null) pluginIntent = new Intent();
        int slot = isAvailable(pluginId, serviceClassName)
                ? SLOTS.acquireForStart(key(pluginId, serviceClassName))
                : PluginServiceSlots.NO_SLOT;
        if (slot == PluginServiceSlots.NO_SLOT) {
            reportUnavailable(context, pluginId, serviceClassName);
            return null;
        }
        Intent routed = containerIntent(context, slot, pluginId, serviceClassName, pluginIntent);
        ComponentName actual = null;
        try {
            if (foreground && !isForegroundCapable(context, routed.getComponent(), pluginId)) {
                return null;
            }
            boolean required = foreground && Build.VERSION.SDK_INT >= 26;
            if (required) routed.putExtra(EXTRA_FOREGROUND, true);
            actual = required
                    ? context.startForegroundService(routed) : context.startService(routed);
        } finally {
            if (actual == null) SLOTS.startSettled(slot);
        }
        return actual == null ? null
                : new ComponentName(context.getPackageName(), serviceClassName);
    }

    /**
     * startForeground() throws without the FOREGROUND_SERVICE permission (Android 9+) or a declared
     * type (Android 14+), and the system then kills the process. Whether the host shipped with both is
     * unknown to a later delivered plugin, so the start is refused instead.
     */
    private static boolean isForegroundCapable(
            Context context, ComponentName container, String pluginId) {
        if (Build.VERSION.SDK_INT < 28) return true;
        String problem;
        try {
            if (context.checkSelfPermission("android.permission.FOREGROUND_SERVICE")
                    != PackageManager.PERMISSION_GRANTED) {
                reportForegroundRefused(context, container, pluginId,
                        "needs the FOREGROUND_SERVICE permission in the host Manifest");
                return false;
            }
            if (Build.VERSION.SDK_INT < 34) return true;
            ServiceInfo info = context.getPackageManager().getServiceInfo(container, 0);
            if (info.getForegroundServiceType() != ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE) {
                return true;
            }
            problem = "has no foregroundServiceType. Declare only the required type and permission "
                    + "in the host Manifest before using startForegroundService";
        } catch (PackageManager.NameNotFoundException error) {
            problem = "is missing from the merged host Manifest";
        }
        reportForegroundRefused(context, container, pluginId, problem);
        return false;
    }

    private static void reportForegroundRefused(
            Context context, ComponentName container, String pluginId, String problem) {
        RuntimeReports.contained("x2c.plugin.service",
                dev.x2c.runtime.X2cEvent.ErrorCodes.UNSUPPORTED_COMPONENT_API, pluginId,
                new IllegalStateException(
                        "Plugin Service container " + container.getClassName() + ' ' + problem),
                context);
    }

    private static Intent containerIntent(
            Context context, int slot, String pluginId, String target, Intent pluginIntent) {
        Intent result = new Intent(context, CONTAINERS[slot]);
        result.putExtra(EXTRA_PLUGIN_ID, pluginId);
        result.putExtra(EXTRA_TARGET_SERVICE, target);
        result.putExtra(EXTRA_PLUGIN_INTENT, new Intent(pluginIntent));
        return result;
    }

    private static String key(String pluginId, String target) {
        return pluginId + '/' + target;
    }

    private static boolean isAvailable(String pluginId, String target) {
        PluginComponentRegistry registry;
        synchronized (LOCK) {
            registry = PLUGINS.get(pluginId);
        }
        return registry != null && target != null && registry.containsService(target);
    }

    private static void reportUnavailable(Context context, String pluginId, String target) {
        boolean exhausted = isAvailable(pluginId, target);
        RuntimeReports.contained("x2c.plugin.service", exhausted
                        ? dev.x2c.runtime.X2cEvent.ErrorCodes.CONTAINER_POOL_EXHAUSTED
                        : dev.x2c.runtime.X2cEvent.ErrorCodes.COMPONENT_UNAVAILABLE,
                pluginId,
                new IllegalStateException(exhausted
                        ? "All " + CONTAINERS.length + " plugin Service containers are in use; "
                                + "cannot run " + target
                        : "Plugin is not installed or does not declare Service " + target),
                context);
    }

    private static String target(String pluginId, Intent intent) {
        if (intent == null || intent.getComponent() == null) return null;
        String target = intent.getComponent().getClassName();
        PluginComponentRegistry registry;
        synchronized (LOCK) {
            registry = PLUGINS.get(pluginId);
        }
        // Null for a plugin whose installation failed but whose threads still hold its Context.
        return registry != null && registry.containsService(target) ? target : null;
    }

    static String targetForPlugin(String pluginId, Intent intent) {
        return target(pluginId, intent);
    }

    private static PluginComponentRegistry registry(String pluginId) {
        synchronized (LOCK) {
            PluginComponentRegistry registry = PLUGINS.get(pluginId);
            if (registry == null) throw new IllegalStateException("Plugin is not installed: " + pluginId);
            return registry;
        }
    }

    private static String required(Intent intent, String name) {
        String value = intent == null ? null : intent.getStringExtra(name);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("Missing plugin Service route: " + name);
        }
        return value;
    }

    /** Presents container callbacks as callbacks of the plugin Service behind them. */
    private static final class RoutedConnection implements ServiceConnection {
        private final ServiceConnection delegate;
        private final String packageName;
        /** Container class name -> plugin component; guarded by {@link #LOCK}. */
        private final Map<String, ComponentName> targets = new HashMap<String, ComponentName>();
        /** One entry per successful bind; guarded by {@link #LOCK}. */
        private final List<Integer> slots = new ArrayList<Integer>();

        RoutedConnection(ServiceConnection delegate, String packageName) {
            this.delegate = delegate;
            this.packageName = packageName;
        }

        void add(int slot, String target) {
            targets.put(CONTAINERS[slot].getName(), new ComponentName(packageName, target));
            slots.add(Integer.valueOf(slot));
        }

        void remove(int slot) {
            slots.remove(Integer.valueOf(slot));
        }

        void releaseSlots() {
            List<Integer> released;
            synchronized (LOCK) {
                released = new ArrayList<Integer>(slots);
                slots.clear();
            }
            for (Integer slot : released) SLOTS.unbound(slot.intValue());
        }

        private ComponentName target(ComponentName container) {
            synchronized (LOCK) {
                ComponentName target = targets.get(container.getClassName());
                return target == null ? container : target;
            }
        }

        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            delegate.onServiceConnected(target(name), service);
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            delegate.onServiceDisconnected(target(name));
        }

        @TargetApi(26)
        @Override public void onBindingDied(ComponentName name) {
            delegate.onBindingDied(target(name));
        }

        @TargetApi(28)
        @Override public void onNullBinding(ComponentName name) {
            delegate.onNullBinding(target(name));
        }
    }
}
