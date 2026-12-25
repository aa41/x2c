package dev.x2c.plugin.runtime;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/** Compile-time replacement root for plugin BroadcastReceiver inheritance chains. */
public abstract class PluginReceiver extends BroadcastReceiver {
    private BroadcastReceiver container;
    private String pluginId;
    private String targetClassName;

    final void attachPlugin(
            BroadcastReceiver container, String pluginId, String targetClassName) {
        if (this.container != null) {
            throw new IllegalStateException("Plugin Receiver is already attached: " + targetClassName);
        }
        this.container = container;
        this.pluginId = pluginId;
        this.targetClassName = targetClassName;
    }

    public final String getPluginId() {
        requireContainer();
        return pluginId;
    }

    public final String getPluginReceiverClassName() {
        requireContainer();
        return targetClassName;
    }

    final void performReceive(Context context, Intent intent) {
        onReceive(context, intent);
    }

    public final void abortPluginBroadcast() { broadcastState().abortBroadcast(); }
    public final void clearPluginAbortBroadcast() { broadcastState().clearAbortBroadcast(); }
    public final boolean getPluginAbortBroadcast() { return broadcastState().getAbortBroadcast(); }
    public final int getPluginResultCode() { return broadcastState().getResultCode(); }
    public final String getPluginResultData() { return broadcastState().getResultData(); }
    public final Bundle getPluginResultExtras(boolean makeMap) {
        return broadcastState().getResultExtras(makeMap);
    }
    public final PendingResult goPluginAsync() { return broadcastState().goAsync(); }
    public final boolean isPluginInitialStickyBroadcast() {
        return broadcastState().isInitialStickyBroadcast();
    }
    public final boolean isPluginOrderedBroadcast() {
        return broadcastState().isOrderedBroadcast();
    }
    public final void setPluginResult(int code, String data, Bundle extras) {
        broadcastState().setResult(code, data, extras);
    }
    public final void setPluginResultCode(int code) { broadcastState().setResultCode(code); }
    public final void setPluginResultData(String data) { broadcastState().setResultData(data); }
    public final void setPluginResultExtras(Bundle extras) {
        broadcastState().setResultExtras(extras);
    }

    /**
     * The host Receiver that holds the state of a routed broadcast. An instance the plugin registered
     * itself with registerReceiver() is called by the framework directly and holds its own state.
     */
    private BroadcastReceiver broadcastState() {
        return container == null ? this : container;
    }

    private BroadcastReceiver requireContainer() {
        if (container == null) {
            throw new IllegalStateException("Plugin Receiver has not been attached to a container");
        }
        return container;
    }
}
