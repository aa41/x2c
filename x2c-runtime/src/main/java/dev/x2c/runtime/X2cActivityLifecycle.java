package dev.x2c.runtime;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Explicit lifecycle bridge shared by normal Activities and resource-free JAR plugins.
 *
 * <p>Callbacks registered here receive the business Activity, not its host container. Callbacks
 * registered directly on the host Application remain native and continue to receive containers.
 * Registration is identity-based and idempotent within one observation scope; unregister using
 * the same callback object and scope. This bridge does not make a plugin delegate a framework-
 * attached Activity or adapt arbitrary host SDKs.</p>
 */
public final class X2cActivityLifecycle {
    private X2cActivityLifecycle() {}

    /** Observes normal Activities and all plugin business Activities in this process. */
    public static void registerActivityLifecycleCallbacks(
            Application.ActivityLifecycleCallbacks callback) {
        register(null, callback);
    }

    /**
     * Observes only the defining plugin loader of {@code ownerClass}. A host-owned class selects
     * the global scope, so the same business code works in normal and plugin builds. Multiple
     * plugin modules deliberately sharing a defining loader also share this observation scope.
     */
    public static void registerActivityLifecycleCallbacks(
            Class<?> ownerClass, Application.ActivityLifecycleCallbacks callback) {
        if (ownerClass == null) {
            X2cSafety.misuse("X2C.registerActivityLifecycleCallbacks",
                    "ownerClass is null; the callback is not registered");
            return;
        }
        register(ownerClass, callback);
    }

    /** Removes a global registration; unrelated loader-scoped registrations remain installed. */
    public static void unregisterActivityLifecycleCallbacks(
            Application.ActivityLifecycleCallbacks callback) {
        unregister(null, callback);
    }

    /** Removes the registration selected by the same owner scope used when registering. */
    public static void unregisterActivityLifecycleCallbacks(
            Class<?> ownerClass, Application.ActivityLifecycleCallbacks callback) {
        if (ownerClass != null) unregister(ownerClass, callback);
    }

    /** {@code owner} null selects the global scope. */
    private static void register(
            Class<?> owner, Application.ActivityLifecycleCallbacks callback) {
        if (callback == null) {
            X2cSafety.misuse("X2C.registerActivityLifecycleCallbacks", "callback is null");
            return;
        }
        ActivityLifecycleRegistry registry;
        synchronized (PENDING) {
            registry = X2C.activityLifecycleRegistryOrNull();
            if (registry == null) {
                // Before X2C.init there is no Application to observe; init registers it.
                PENDING.add(new Pending(owner, callback));
            }
        }
        if (registry == null) {
            X2cSafety.misuse("X2C.registerActivityLifecycleCallbacks",
                    "called before X2C.init; registration is deferred until init");
            return;
        }
        try {
            registry.register(scope(owner), callback);
        } catch (RuntimeException failure) {
            X2cSafety.misuse("X2C.registerActivityLifecycleCallbacks", failure);
        }
    }

    private static void unregister(
            Class<?> owner, Application.ActivityLifecycleCallbacks callback) {
        if (callback == null) return;
        ActivityLifecycleRegistry registry;
        synchronized (PENDING) {
            Iterator<Pending> pending = PENDING.iterator();
            while (pending.hasNext()) {
                Pending entry = pending.next();
                if (entry.owner == owner && entry.callback == callback) pending.remove();
            }
            registry = X2C.activityLifecycleRegistryOrNull();
        }
        if (registry == null) return;
        try {
            registry.unregister(scope(owner), callback);
        } catch (RuntimeException failure) {
            X2cSafety.misuse("X2C.unregisterActivityLifecycleCallbacks", failure);
        }
    }

    /** Called once X2C is bound to an Application. */
    static void registerPending() {
        List<Pending> deferred;
        synchronized (PENDING) {
            deferred = new ArrayList<Pending>(PENDING);
            PENDING.clear();
        }
        for (Pending entry : deferred) register(entry.owner, entry.callback);
    }

    private static final List<Pending> PENDING = new ArrayList<Pending>();

    private static final class Pending {
        final Class<?> owner;
        final Application.ActivityLifecycleCallbacks callback;

        Pending(Class<?> owner, Application.ActivityLifecycleCallbacks callback) {
            this.owner = owner;
            this.callback = callback;
        }
    }

    private static ClassLoader scope(Class<?> owner) {
        if (owner == null) return null;
        if (X2C.isPlugin(owner)) return owner.getClassLoader();
        try {
            if (X2C.requireHostClassLoader().loadClass(owner.getName()) == owner) return null;
        } catch (ClassNotFoundException ignored) {
            // Handled as an unknown child loader below.
        }
        // Never widen unknown code to the global scope; it observes its own Activities only.
        X2cSafety.misuse("X2cActivityLifecycle", "Lifecycle owner is neither host-owned nor from a "
                + "registered plugin loader; it only observes its own loader: " + owner.getName());
        return owner.getClassLoader();
    }

    /**
     * Host-container contract. Return null before the business delegate has been attached; keep
     * returning the same delegate through the post-destroyed notification. Business Activities
     * must not implement this interface themselves.
     */
    public interface ActivitySource {
        Activity getLifecycleActivity();
    }

    /**
     * Counterpart of {@link ActivitySource}, implemented by the runtime's plugin Activity root only;
     * see {@link X2C#frameworkActivity}.
     */
    public interface ContainedActivity {
        /** The host container; throws before the container attached this Activity. */
        Activity getContainerActivity();
    }

    /**
     * Runtime integration hook, not a business notification API. The container calls this once,
     * after delegate attachment and before business onCreate. Native PreCreated occurs too early
     * to expose that delegate; on API 29+ this supplies its corresponding plugin notification.
     */
    public static void dispatchPluginActivityPreCreated(Activity container, Bundle state) {
        ActivityLifecycleRegistry registry = X2C.activityLifecycleRegistryOrNull();
        if (registry == null || !(container instanceof ActivitySource)
                || ((ActivitySource) container).getLifecycleActivity() == null) {
            X2cSafety.misuse("X2cActivityLifecycle.dispatchPluginActivityPreCreated",
                    "requires a bound runtime and a container with an attached plugin Activity");
            return;
        }
        registry.dispatchPluginActivityPreCreated(container, state);
    }
}
