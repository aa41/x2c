package dev.x2c.plugin.runtime;

import android.app.Service;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.IBinder;
import android.util.Log;

/** Real manifest Service that owns the framework token and forwards to one plugin delegate. */
public abstract class PluginContainerService extends Service {
    private static final String TAG = "X2cPluginService";
    private PluginService pluginService;

    @Override public void onCreate() {
        super.onCreate();
        PluginService delegate;
        try {
            delegate = PluginServiceManager.createDelegate(this);
        } catch (RuntimeException unavailable) {
            // The framework may restart this container after process death to deliver pending
            // starts. Routes are process-local, so there is no plugin to forward to: stop instead
            // of crashing the host in the background.
            Log.w(TAG, "Plugin Service route unavailable; stopping " + getClass().getName(),
                    unavailable);
            return;
        }
        pluginService = delegate;
        delegate.performCreate();
        PluginServiceManager.containerCreated(this, delegate);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (pluginService == null) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (intent == null) return START_NOT_STICKY;
        PluginService delegate = pluginService;
        PluginServiceManager.verifyTarget(delegate, intent);
        int result = delegate.performStartCommand(
                PluginServiceManager.requirePluginIntent(intent), flags, startId);
        if (result != START_NOT_STICKY) {
            throw new IllegalStateException(
                    "Plugin Services must return START_NOT_STICKY; sticky process restart "
                            + "cannot safely restore a class-only plugin");
        }
        return result;
    }

    @Override public IBinder onBind(Intent intent) {
        PluginService delegate = pluginService;
        if (delegate == null) return null;
        PluginServiceManager.verifyTarget(delegate, intent);
        return delegate.performBind(PluginServiceManager.requirePluginIntent(intent));
    }

    @Override public boolean onUnbind(Intent intent) {
        return pluginService != null
                && pluginService.performUnbind(PluginServiceManager.requirePluginIntent(intent));
    }

    @Override public void onRebind(Intent intent) {
        if (pluginService != null) {
            pluginService.performRebind(PluginServiceManager.requirePluginIntent(intent));
        }
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        if (pluginService != null) {
            pluginService.performTaskRemoved(PluginServiceManager.requirePluginIntent(rootIntent));
        }
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (pluginService != null) pluginService.performConfigurationChanged(newConfig);
    }

    @Override public void onLowMemory() {
        super.onLowMemory();
        if (pluginService != null) pluginService.performLowMemory();
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (pluginService != null) pluginService.performTrimMemory(level);
    }

    @Override public void onDestroy() {
        if (pluginService != null) pluginService.performDestroy();
        PluginServiceManager.containerDestroyed(this);
        super.onDestroy();
    }
}
