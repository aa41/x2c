package dev.x2c.plugin.runtime;

import android.annotation.TargetApi;
import android.app.Application;
import android.app.Notification;
import android.app.Service;

/**
 * Targets of rewritten final Service calls in plugin bytecode. A plugin Service answers through its
 * host container; any other Service keeps the framework behavior.
 */
public final class ServiceApiBridge {
    private ServiceApiBridge() {}

    public static Application getApplication(Service service) {
        return service instanceof PluginService
                ? ((PluginService) service).getPluginApplication() : service.getApplication();
    }

    public static void stopSelf(Service service) {
        if (service instanceof PluginService) ((PluginService) service).stopPluginSelf();
        else service.stopSelf();
    }

    public static void stopSelf(Service service, int startId) {
        if (service instanceof PluginService) ((PluginService) service).stopPluginSelf(startId);
        else service.stopSelf(startId);
    }

    public static boolean stopSelfResult(Service service, int startId) {
        return service instanceof PluginService
                ? ((PluginService) service).stopPluginSelfResult(startId)
                : service.stopSelfResult(startId);
    }

    public static void startForeground(Service service, int id, Notification notification) {
        if (service instanceof PluginService) {
            ((PluginService) service).startPluginForeground(id, notification);
        } else {
            service.startForeground(id, notification);
        }
    }

    @TargetApi(29)
    public static void startForeground(
            Service service, int id, Notification notification, int foregroundServiceType) {
        if (service instanceof PluginService) {
            ((PluginService) service).startPluginForeground(
                    id, notification, foregroundServiceType);
        } else {
            service.startForeground(id, notification, foregroundServiceType);
        }
    }

    public static void stopForeground(Service service, boolean removeNotification) {
        if (service instanceof PluginService) {
            ((PluginService) service).stopPluginForeground(removeNotification);
        } else {
            service.stopForeground(removeNotification);
        }
    }

    @TargetApi(24)
    public static void stopForeground(Service service, int flags) {
        if (service instanceof PluginService) {
            ((PluginService) service).stopPluginForeground(flags);
        } else {
            service.stopForeground(flags);
        }
    }

    @TargetApi(29)
    public static int getForegroundServiceType(Service service) {
        return service instanceof PluginService
                ? ((PluginService) service).getPluginForegroundServiceType()
                : service.getForegroundServiceType();
    }
}
