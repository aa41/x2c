package dev.x2c.plugin.runtime;

import android.annotation.TargetApi;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Build;
import android.os.IBinder;

/** Real manifest Service that owns the framework token and forwards to one plugin delegate. */
public abstract class PluginContainerService extends Service {
    private static final String PLACEHOLDER_CHANNEL = "x2c_plugin_service";
    private static final int PLACEHOLDER_ID = 0x78326370;
    private PluginService pluginService;

    @Override public void onCreate() {
        super.onCreate();
        PluginService delegate;
        try {
            delegate = PluginServiceManager.createDelegate(this);
        } catch (RuntimeException | LinkageError unavailable) {
            // The framework may restart this container after process death to deliver pending
            // starts. Routes are process-local, so there is no plugin to forward to: stop instead
            // of crashing the host in the background.
            RuntimeReports.componentUnavailable("service", this, null, unavailable);
            return;
        }
        pluginService = delegate;
        delegate.performCreate();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        PluginServiceManager.startDelivered(this);
        PluginService delegate = pluginService;
        if (delegate == null || (intent != null && !isRoutedTo(delegate, intent))) {
            if (intent != null
                    && intent.getBooleanExtra(PluginServiceManager.EXTRA_FOREGROUND, false)) {
                satisfyForegroundStart();
            }
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (intent == null) return START_NOT_STICKY;
        int result = delegate.performStartCommand(
                PluginServiceManager.requirePluginIntent(intent), flags, startId);
        if (result != START_NOT_STICKY) {
            // A sticky restart would recreate this container in a process where the plugin is
            // not loaded. Downgrade instead of crashing every start of the Service.
            RuntimeReports.contained("x2c.plugin.service",
                    dev.x2c.runtime.X2cEvent.ErrorCodes.UNSUPPORTED_COMPONENT_API,
                    delegate.getPluginId(),
                    new IllegalStateException("Plugin Service "
                            + delegate.getPluginServiceClassName() + " returned " + result
                            + " from onStartCommand; only START_NOT_STICKY is supported"),
                    this);
        }
        return START_NOT_STICKY;
    }

    /**
     * After startForegroundService() the system kills the process unless the Service calls
     * startForeground() before it stops. Without a delegate nobody else would, so enter and leave
     * the foreground here with a placeholder that is removed before it becomes visible.
     */
    @TargetApi(26)
    private void satisfyForegroundStart() {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager manager =
                    (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            manager.createNotificationChannel(new NotificationChannel(
                    PLACEHOLDER_CHANNEL, getApplicationInfo().loadLabel(getPackageManager()),
                    NotificationManager.IMPORTANCE_MIN));
            startForeground(PLACEHOLDER_ID, new Notification.Builder(this, PLACEHOLDER_CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
                    .build());
            stopForeground(true);
        } catch (RuntimeException refused) {
            RuntimeReports.componentUnavailable("service", this, null, refused);
        }
    }

    // Foreground time limits (shortService on API 34, dataSync/mediaProcessing on API 35): the
    // system kills the process when the Service keeps running after onTimeout, so stop it even if
    // the plugin does not handle the callback.
    @TargetApi(34)
    @Override public void onTimeout(int startId) {
        try {
            if (pluginService != null) pluginService.onTimeout(startId);
        } finally {
            leaveForeground();
        }
    }

    @TargetApi(35)
    @Override public void onTimeout(int startId, int fgsType) {
        try {
            if (pluginService != null) pluginService.onTimeout(startId, fgsType);
        } finally {
            leaveForeground();
        }
    }

    private void leaveForeground() {
        RuntimeReports.contained("x2c.plugin.service",
                dev.x2c.runtime.X2cEvent.ErrorCodes.UNSUPPORTED_COMPONENT_API,
                pluginService == null ? null : pluginService.getPluginId(),
                new IllegalStateException("Foreground time limit reached; Service stopped"), this);
        stopForeground(true);
        stopSelf();
    }

    @Override public IBinder onBind(Intent intent) {
        PluginService delegate = pluginService;
        if (delegate == null || !isRoutedTo(delegate, intent)) return null;
        return delegate.performBind(PluginServiceManager.requirePluginIntent(intent));
    }

    private boolean isRoutedTo(PluginService delegate, Intent intent) {
        try {
            PluginServiceManager.verifyTarget(delegate, intent);
            return true;
        } catch (RuntimeException mismatch) {
            RuntimeReports.componentUnavailable("service", this, delegate.getPluginId(), mismatch);
            return false;
        }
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
        try {
            if (pluginService != null) pluginService.performDestroy();
        } finally {
            PluginServiceManager.containerDestroyed(this);
            super.onDestroy();
        }
    }
}
