package dev.x2c.plugin.runtime;

import android.annotation.TargetApi;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.view.Display;
import android.view.LayoutInflater;
import java.util.concurrent.Executor;

/** Context facade that routes explicit component Intents within one installed plugin. */
final class PluginContext extends ContextWrapper {
    private final String pluginId;
    private final ClassLoader pluginClassLoader;
    private LayoutInflater layoutInflater;

    PluginContext(Context base, String pluginId, ClassLoader pluginClassLoader) {
        super(base);
        this.pluginId = pluginId;
        this.pluginClassLoader = pluginClassLoader;
    }

    @Override public Context getApplicationContext() {
        return dev.x2c.runtime.X2C.hostApplication();
    }

    @Override public ClassLoader getClassLoader() {
        return pluginClassLoader;
    }

    /** Views inflated through this Context must keep it, so their Intents stay routable. */
    @Override public Object getSystemService(String name) {
        if (!LAYOUT_INFLATER_SERVICE.equals(name)) return super.getSystemService(name);
        synchronized (this) {
            if (layoutInflater == null) {
                layoutInflater = LayoutInflater.from(getBaseContext()).cloneInContext(this);
            }
            return layoutInflater;
        }
    }

    @Override public void startActivity(Intent intent) {
        startActivity(intent, null);
    }

    @Override public void startActivity(Intent intent, Bundle options) {
        String target = PluginActivityManager.targetForPlugin(pluginId, intent);
        if (target == null) super.startActivity(intent, options);
        else PluginActivityManager.startActivity(this, pluginId, target, intent, options);
    }

    @Override public void startActivities(Intent[] intents) {
        startActivities(intents, null);
    }

    @Override public void startActivities(Intent[] intents, Bundle options) {
        Intent[] routed = PluginActivityManager.routeActivities(this, pluginId, intents);
        if (routed != null) super.startActivities(routed, options);
    }

    @Override public ComponentName startService(Intent intent) {
        String target = PluginServiceManager.targetForPlugin(pluginId, intent);
        return target == null
                ? super.startService(intent)
                : PluginServiceManager.startService(this, pluginId, target, intent);
    }

    @Override public ComponentName startForegroundService(Intent intent) {
        String target = PluginServiceManager.targetForPlugin(pluginId, intent);
        if (target != null) {
            return PluginServiceManager.startForegroundService(this, pluginId, target, intent);
        }
        return Build.VERSION.SDK_INT >= 26
                ? super.startForegroundService(intent)
                : super.startService(intent);
    }

    @Override public boolean stopService(Intent intent) {
        String target = PluginServiceManager.targetForPlugin(pluginId, intent);
        return target == null
                ? super.stopService(intent)
                : PluginServiceManager.stopService(this, pluginId, target);
    }

    @Override public boolean bindService(
            Intent intent, ServiceConnection connection, int flags) {
        String target = PluginServiceManager.targetForPlugin(pluginId, intent);
        return target == null
                ? super.bindService(intent, connection, flags)
                : PluginServiceManager.bindService(
                        this, pluginId, target, intent, connection, flags);
    }

    @TargetApi(29)
    @Override public boolean bindService(
            Intent intent, int flags, Executor executor, ServiceConnection connection) {
        String target = PluginServiceManager.targetForPlugin(pluginId, intent);
        return target == null
                ? super.bindService(intent, flags, executor, connection)
                : PluginServiceManager.bindService(
                        this, pluginId, target, intent, connection, flags, executor);
    }

    @TargetApi(34)
    @Override public boolean bindService(
            Intent intent, ServiceConnection connection, final BindServiceFlags flags) {
        String target = PluginServiceManager.targetForPlugin(pluginId, intent);
        if (target == null) return super.bindService(intent, connection, flags);
        return PluginServiceManager.bindService(this, pluginId, target, intent, connection,
                new PluginServiceManager.Binding() {
                    @Override public boolean bind(
                            Context host, Intent routed, ServiceConnection wrapper) {
                        return host.bindService(routed, wrapper, flags);
                    }
                });
    }

    @TargetApi(34)
    @Override public boolean bindService(Intent intent, final BindServiceFlags flags,
            final Executor executor, ServiceConnection connection) {
        String target = PluginServiceManager.targetForPlugin(pluginId, intent);
        if (target == null) return super.bindService(intent, flags, executor, connection);
        return PluginServiceManager.bindService(this, pluginId, target, intent, connection,
                new PluginServiceManager.Binding() {
                    @Override public boolean bind(
                            Context host, Intent routed, ServiceConnection wrapper) {
                        return host.bindService(routed, flags, executor, wrapper);
                    }
                });
    }

    @Override public void unbindService(ServiceConnection connection) {
        if (!PluginServiceManager.unbindIfPlugin(this, connection)) {
            super.unbindService(connection);
        }
    }

    @Override public void sendBroadcast(Intent intent) {
        sendBroadcast(intent, null);
    }

    @Override public void sendBroadcast(Intent intent, String receiverPermission) {
        String target = PluginReceiverManager.targetForPlugin(pluginId, intent);
        if (target == null) super.sendBroadcast(intent, receiverPermission);
        else PluginReceiverManager.sendBroadcast(
                this, pluginId, target, intent, receiverPermission);
    }

    @Override public void sendOrderedBroadcast(
            Intent intent,
            String receiverPermission,
            BroadcastReceiver resultReceiver,
            Handler scheduler,
            int initialCode,
            String initialData,
            Bundle initialExtras) {
        String target = PluginReceiverManager.targetForPlugin(pluginId, intent);
        if (target == null) {
            super.sendOrderedBroadcast(
                    intent, receiverPermission, resultReceiver, scheduler,
                    initialCode, initialData, initialExtras);
            return;
        }
        PluginReceiverManager.sendOrderedBroadcast(
                this, pluginId, target, intent, receiverPermission,
                resultReceiver, scheduler, initialCode, initialData, initialExtras);
    }

    // Broadcast options and app-op filters restrict delivery to other applications; a routed
    // broadcast stays inside this one, so the overloads only differ from the above by name.

    @TargetApi(33)
    @Override public void sendBroadcast(
            Intent intent, String receiverPermission, Bundle options) {
        if (PluginReceiverManager.targetForPlugin(pluginId, intent) == null) {
            super.sendBroadcast(intent, receiverPermission, options);
        } else {
            sendBroadcast(intent, receiverPermission);
        }
    }

    @Override public void sendOrderedBroadcast(Intent intent, String receiverPermission) {
        if (PluginReceiverManager.targetForPlugin(pluginId, intent) == null) {
            super.sendOrderedBroadcast(intent, receiverPermission);
        } else {
            sendOrderedBroadcast(intent, receiverPermission, null, null,
                    android.app.Activity.RESULT_OK, null, null);
        }
    }

    @TargetApi(33)
    @Override public void sendOrderedBroadcast(
            Intent intent, String receiverPermission, Bundle options) {
        if (PluginReceiverManager.targetForPlugin(pluginId, intent) == null) {
            super.sendOrderedBroadcast(intent, receiverPermission, options);
        } else {
            sendOrderedBroadcast(intent, receiverPermission);
        }
    }

    @TargetApi(30)
    @Override public void sendOrderedBroadcast(Intent intent, String receiverPermission,
            String receiverAppOp, BroadcastReceiver resultReceiver, Handler scheduler,
            int initialCode, String initialData, Bundle initialExtras) {
        if (PluginReceiverManager.targetForPlugin(pluginId, intent) == null) {
            super.sendOrderedBroadcast(intent, receiverPermission, receiverAppOp, resultReceiver,
                    scheduler, initialCode, initialData, initialExtras);
        } else {
            sendOrderedBroadcast(intent, receiverPermission, resultReceiver, scheduler,
                    initialCode, initialData, initialExtras);
        }
    }

    @TargetApi(34)
    @Override public void sendOrderedBroadcast(Intent intent, String receiverPermission,
            Bundle options, BroadcastReceiver resultReceiver, Handler scheduler,
            int initialCode, String initialData, Bundle initialExtras) {
        if (PluginReceiverManager.targetForPlugin(pluginId, intent) == null) {
            super.sendOrderedBroadcast(intent, receiverPermission, options, resultReceiver,
                    scheduler, initialCode, initialData, initialExtras);
        } else {
            sendOrderedBroadcast(intent, receiverPermission, resultReceiver, scheduler,
                    initialCode, initialData, initialExtras);
        }
    }

    // A derived Context must keep routing plugin components and the plugin ClassLoader.

    @Override public Context createConfigurationContext(Configuration configuration) {
        return derive(super.createConfigurationContext(configuration));
    }

    @Override public Context createDisplayContext(Display display) {
        return derive(super.createDisplayContext(display));
    }

    @TargetApi(24)
    @Override public Context createDeviceProtectedStorageContext() {
        return derive(super.createDeviceProtectedStorageContext());
    }

    @TargetApi(30)
    @Override public Context createAttributionContext(String attributionTag) {
        return derive(super.createAttributionContext(attributionTag));
    }

    @TargetApi(30)
    @Override public Context createWindowContext(int type, Bundle options) {
        return derive(super.createWindowContext(type, options));
    }

    @TargetApi(31)
    @Override public Context createWindowContext(Display display, int type, Bundle options) {
        return derive(super.createWindowContext(display, type, options));
    }

    private Context derive(Context context) {
        return new PluginContext(context, pluginId, pluginClassLoader);
    }
}
