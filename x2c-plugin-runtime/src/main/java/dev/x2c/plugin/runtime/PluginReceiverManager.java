package dev.x2c.plugin.runtime;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import dev.x2c.plugin.api.PluginComponentRegistry;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Explicit, non-exported BroadcastReceiver router. */
public final class PluginReceiverManager {
    private static final String EXTRA_PLUGIN_ID = "dev.x2c.plugin.receiver.PLUGIN_ID";
    private static final String EXTRA_TARGET_RECEIVER = "dev.x2c.plugin.receiver.TARGET";
    private static final String EXTRA_PLUGIN_INTENT = "dev.x2c.plugin.receiver.INTENT";
    private static final Object LOCK = new Object();
    private static final Map<String, PluginComponentRegistry> PLUGINS =
            new HashMap<String, PluginComponentRegistry>();

    private PluginReceiverManager() {}

    static void install(PluginComponentRegistry registry) {
        synchronized (LOCK) {
            PluginComponentRegistry previous = PLUGINS.get(registry.pluginId());
            if (previous != null && previous != registry) {
                throw new IllegalStateException(
                        "Plugin Receivers are already installed: " + registry.pluginId());
            }
            PLUGINS.put(registry.pluginId(), registry);
        }
    }

    static void uninstall(String pluginId) {
        synchronized (LOCK) {
            PLUGINS.remove(pluginId);
        }
    }

    public static void sendBroadcast(
            Context context, String pluginId, String receiverClassName, Intent pluginIntent) {
        sendBroadcast(context, pluginId, receiverClassName, pluginIntent, null);
    }

    public static void sendBroadcast(
            Context context,
            String pluginId,
            String receiverClassName,
            Intent pluginIntent,
            String receiverPermission) {
        Intent routed = routedOrNull(context, pluginId, receiverClassName, pluginIntent);
        if (routed == null) return;
        if (receiverPermission == null) context.sendBroadcast(routed);
        else context.sendBroadcast(routed, receiverPermission);
    }

    public static void sendOrderedBroadcast(
            Context context,
            String pluginId,
            String receiverClassName,
            Intent pluginIntent,
            String receiverPermission,
            BroadcastReceiver resultReceiver,
            int initialCode,
            String initialData,
            Bundle initialExtras) {
        sendOrderedBroadcast(context, pluginId, receiverClassName, pluginIntent,
                receiverPermission, resultReceiver, null, initialCode, initialData,
                initialExtras);
    }

    /** {@code scheduler} only selects the thread of {@code resultReceiver}, as in Context. */
    public static void sendOrderedBroadcast(
            Context context,
            String pluginId,
            String receiverClassName,
            Intent pluginIntent,
            String receiverPermission,
            BroadcastReceiver resultReceiver,
            android.os.Handler scheduler,
            int initialCode,
            String initialData,
            Bundle initialExtras) {
        Intent routed = routedOrNull(context, pluginId, receiverClassName, pluginIntent);
        if (routed == null) return;
        context.sendOrderedBroadcast(
                routed,
                receiverPermission,
                resultReceiver,
                scheduler,
                initialCode,
                initialData,
                initialExtras);
    }

    /**
     * Delivers a routed broadcast. A broadcast queued before process death can arrive before the
     * plugin is loaded, or after an upgrade removed the Receiver; such a broadcast is dropped and
     * reported as {@code COMPONENT_UNAVAILABLE} instead of crashing the host.
     */
    static void dispatch(BroadcastReceiver container, Context context, Intent routedIntent) {
        String pluginId = null;
        PluginReceiver receiver;
        Intent pluginIntent;
        try {
            pluginId = required(routedIntent, EXTRA_PLUGIN_ID);
            String target = required(routedIntent, EXTRA_TARGET_RECEIVER);
            PluginComponentRegistry registry = registry(pluginId);
            if (!registry.containsReceiver(target)) {
                throw new SecurityException("Unknown routed plugin Receiver: " + target);
            }
            BroadcastReceiver raw = registry.createReceiver(target);
            if (!(raw instanceof PluginReceiver)) {
                throw new IllegalStateException("Receiver was not transformed to PluginReceiver: "
                        + (raw == null ? "null" : raw.getClass().getName()));
            }
            receiver = (PluginReceiver) raw;
            receiver.attachPlugin(container, pluginId, target);
            pluginIntent = routedIntent.getParcelableExtra(EXTRA_PLUGIN_INTENT);
            if (pluginIntent == null) pluginIntent = new Intent();
            pluginIntent.setExtrasClassLoader(raw.getClass().getClassLoader());
        } catch (RuntimeException | LinkageError unavailable) {
            RuntimeReports.componentUnavailable("receiver", container, pluginId, unavailable);
            return;
        }
        receiver.performReceive(new PluginContext(
                context, pluginId, receiver.getClass().getClassLoader()), pluginIntent);
    }

    /** Null (reported) when no such Receiver is installed; Android also drops such broadcasts. */
    private static Intent routedOrNull(
            Context context, String pluginId, String target, Intent pluginIntent) {
        try {
            Objects.requireNonNull(context, "context");
            return containerIntent(context, pluginId, target, pluginIntent);
        } catch (RuntimeException unavailable) {
            RuntimeReports.componentUnavailable("receiver", context, pluginId, unavailable);
            return null;
        }
    }

    private static Intent containerIntent(
            Context context, String pluginId, String target, Intent pluginIntent) {
        Objects.requireNonNull(pluginIntent, "pluginIntent");
        PluginComponentRegistry registry = registry(pluginId);
        if (!registry.containsReceiver(target)) {
            throw new IllegalArgumentException("Unknown plugin Receiver: " + target);
        }
        Intent result = new Intent(context, PluginContainerReceiver.class);
        result.putExtra(EXTRA_PLUGIN_ID, pluginId);
        result.putExtra(EXTRA_TARGET_RECEIVER, target);
        result.putExtra(EXTRA_PLUGIN_INTENT, new Intent(pluginIntent));
        return result;
    }

    private static PluginComponentRegistry registry(String pluginId) {
        synchronized (LOCK) {
            PluginComponentRegistry registry = PLUGINS.get(pluginId);
            if (registry == null) throw new IllegalStateException("Plugin is not installed: " + pluginId);
            return registry;
        }
    }

    static String targetForPlugin(String pluginId, Intent intent) {
        if (intent == null || intent.getComponent() == null) return null;
        String target = intent.getComponent().getClassName();
        PluginComponentRegistry registry;
        synchronized (LOCK) {
            registry = PLUGINS.get(pluginId);
        }
        // Null for a plugin whose installation failed but whose threads still hold its Context.
        return registry != null && registry.containsReceiver(target) ? target : null;
    }

    private static String required(Intent intent, String name) {
        String value = intent == null ? null : intent.getStringExtra(name);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("Missing plugin Receiver route: " + name);
        }
        return value;
    }
}
