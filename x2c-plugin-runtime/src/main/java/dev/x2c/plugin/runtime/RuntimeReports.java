package dev.x2c.plugin.runtime;

import android.util.Log;
import dev.x2c.runtime.X2cEvent;
import dev.x2c.runtime.X2cMonitor;

/**
 * Reports failures that the runtime contained instead of letting them crash the host.
 *
 * <p>Framework-driven entry points (container restore, routed broadcasts, provider calls, Service
 * starts) must never throw an SDK exception into the host process. They log, report a stable
 * {@link X2cEvent.ErrorCodes} value through {@link X2cMonitor}, and fall back to a safe result.
 * Exceptions thrown by plugin business code itself are deliberately not contained here: they
 * propagate exactly as they would from a native component.</p>
 */
final class RuntimeReports {
    private static final String TAG = "X2cPluginRuntime";

    private RuntimeReports() {}

    /** Reports a component the framework addressed but this process cannot serve. */
    static void componentUnavailable(
            String component, Object container, String pluginId, Throwable error) {
        contained("x2c.plugin." + component, X2cEvent.ErrorCodes.COMPONENT_UNAVAILABLE,
                pluginId, error, container);
    }

    static void contained(
            String eventName, String errorCode, String pluginId, Throwable error, Object container) {
        Log.w(TAG, eventName + ' ' + errorCode + " plugin=" + pluginId, error);
        X2cEvent.Builder event = X2cEvent.builder(eventName)
                .failure(errorCode, error)
                .plugin(pluginId, 0L);
        if (container != null) {
            event.attribute("container", container instanceof Class
                    ? ((Class<?>) container).getName() : container.getClass().getName());
        }
        X2cMonitor.report(event);
    }
}
