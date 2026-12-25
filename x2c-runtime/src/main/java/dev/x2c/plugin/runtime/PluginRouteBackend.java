package dev.x2c.plugin.runtime;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/**
 * Loads and opens delivered plugins for {@link X2cRouter}. The implementation lives in
 * {@code x2c-plugin-runtime}, so a host that only packages normal AARs can route without the plugin
 * containers.
 */
interface PluginRouteBackend {
    /** Main-thread result of {@link #prepare}. */
    interface Callback {
        void onReady();

        void onFailed(String errorCode, Throwable error);
    }

    /** Never loads anything. */
    boolean canOpen(String pluginId, String path);

    /** Loads the plugin when needed, waiting up to {@code waitMs} for the configuration result. */
    void prepare(String pluginId, long waitMs, Callback callback);

    /**
     * Starts the page of a prepared plugin and returns null, or the error code when the route does
     * not lead to an available page. {@code requestCode < 0} starts without a result.
     *
     * @throws RuntimeException when Android or the caller's Context rejects the launch
     */
    String launch(Context context, String pluginId, String path, Intent intent, int requestCode,
            Bundle activityOptions);
}
