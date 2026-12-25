package dev.x2c.plugin.runtime;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import dev.x2c.plugin.loader.PluginException;
import dev.x2c.runtime.X2cEvent.ErrorCodes;

/**
 * Connects {@link X2cRouter} to delivered plugins. Registered by the static initializers of
 * {@link PluginActivityManager} and {@link X2cPluginManager}: until one of them is used, no plugin is
 * installed or configured and the router's own {@code NOT_CONFIGURED} answer is the right one.
 */
final class DeliveredPluginRoutes implements PluginRouteBackend {
    private DeliveredPluginRoutes() {}

    static void register() {
        X2cRouter.setPluginBackend(new DeliveredPluginRoutes());
    }

    @Override public boolean canOpen(String pluginId, String path) {
        if (PluginActivityManager.isInstalled(pluginId)) {
            String activity = PluginActivityManager.resolveRoute(pluginId, path);
            return activity != null && !X2cPluginManager.isPageBlocked(pluginId, activity);
        }
        return X2cPluginManager.isInitialized()
                && X2cPluginManager.get().isLoadable(pluginId);
    }

    @Override public void prepare(
            final String pluginId, long waitMs, final Callback callback) {
        if (PluginActivityManager.isInstalled(pluginId)) {
            callback.onReady();
            return;
        }
        if (!X2cPluginManager.isInitialized()) {
            callback.onFailed(ErrorCodes.NOT_CONFIGURED, null);
            return;
        }
        final X2cPluginManager manager = X2cPluginManager.get();
        if (manager.isLoadable(pluginId)) {
            load(manager, pluginId, callback);
            return;
        }
        if (waitMs <= 0 || manager.isConfigured()) {
            callback.onFailed(notLoadableCode(manager, pluginId), null);
            return;
        }
        manager.awaitLoadable(pluginId, waitMs, new X2cPluginManager.ReadinessCallback() {
            @Override public void onResult(boolean loadable) {
                if (loadable) {
                    load(manager, pluginId, callback);
                } else {
                    callback.onFailed(manager.isConfigured()
                            ? notLoadableCode(manager, pluginId)
                            : ErrorCodes.ROUTE_WAIT_TIMEOUT, null);
                }
            }
        });
    }

    private static String notLoadableCode(X2cPluginManager manager, String pluginId) {
        return manager.isCrashBlocked(pluginId)
                ? ErrorCodes.PLUGIN_CRASH_BLOCKED : ErrorCodes.NOT_CONFIGURED;
    }

    private static void load(
            X2cPluginManager manager, String pluginId, final Callback callback) {
        manager.loadAsync(pluginId, new X2cPluginManager.LoadCallback() {
            @Override public void onLoaded(X2cPluginManager.LoadedPlugin plugin) {
                callback.onReady();
            }

            @Override public void onFailed(PluginException error) {
                callback.onFailed(error.errorCode, error);
            }
        });
    }

    @Override public String launch(Context context, String pluginId, String path, Intent intent,
            int requestCode, Bundle activityOptions) {
        String activity = PluginActivityManager.resolveRoute(pluginId, path);
        if (activity == null) return ErrorCodes.ROUTE_NOT_FOUND;
        if (X2cPluginManager.isPageBlocked(pluginId, activity)) {
            return ErrorCodes.PLUGIN_CRASH_BLOCKED;
        }
        if (context instanceof Activity && ((Activity) context).isDestroyed()) {
            // The user left the calling page while the plugin was being prepared.
            throw new IllegalStateException("Calling Activity is already destroyed");
        }
        if (requestCode >= 0) {
            PluginActivityManager.launchForResult(X2cRouter.requireActivity(context),
                    pluginId, activity, intent, requestCode, activityOptions);
        } else {
            PluginActivityManager.launch(context, pluginId, activity, intent, activityOptions);
        }
        return null;
    }
}
