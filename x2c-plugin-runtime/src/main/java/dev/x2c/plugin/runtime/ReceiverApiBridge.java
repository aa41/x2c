package dev.x2c.plugin.runtime;

import android.content.BroadcastReceiver;
import android.os.Bundle;

/**
 * Targets of rewritten final BroadcastReceiver calls in plugin bytecode. A routed plugin Receiver
 * answers through the host Receiver; any other Receiver keeps the framework behavior.
 */
public final class ReceiverApiBridge {
    private ReceiverApiBridge() {}

    public static void abortBroadcast(BroadcastReceiver receiver) {
        if (receiver instanceof PluginReceiver) ((PluginReceiver) receiver).abortPluginBroadcast();
        else receiver.abortBroadcast();
    }

    public static void clearAbortBroadcast(BroadcastReceiver receiver) {
        if (receiver instanceof PluginReceiver) ((PluginReceiver) receiver).clearPluginAbortBroadcast();
        else receiver.clearAbortBroadcast();
    }

    public static boolean getAbortBroadcast(BroadcastReceiver receiver) {
        return receiver instanceof PluginReceiver
                ? ((PluginReceiver) receiver).getPluginAbortBroadcast() : receiver.getAbortBroadcast();
    }

    public static int getResultCode(BroadcastReceiver receiver) {
        return receiver instanceof PluginReceiver
                ? ((PluginReceiver) receiver).getPluginResultCode() : receiver.getResultCode();
    }

    public static String getResultData(BroadcastReceiver receiver) {
        return receiver instanceof PluginReceiver
                ? ((PluginReceiver) receiver).getPluginResultData() : receiver.getResultData();
    }

    public static Bundle getResultExtras(BroadcastReceiver receiver, boolean makeMap) {
        return receiver instanceof PluginReceiver
                ? ((PluginReceiver) receiver).getPluginResultExtras(makeMap) : receiver.getResultExtras(makeMap);
    }

    public static BroadcastReceiver.PendingResult goAsync(BroadcastReceiver receiver) {
        return receiver instanceof PluginReceiver
                ? ((PluginReceiver) receiver).goPluginAsync() : receiver.goAsync();
    }

    public static boolean isInitialStickyBroadcast(BroadcastReceiver receiver) {
        return receiver instanceof PluginReceiver
                ? ((PluginReceiver) receiver).isPluginInitialStickyBroadcast() : receiver.isInitialStickyBroadcast();
    }

    public static boolean isOrderedBroadcast(BroadcastReceiver receiver) {
        return receiver instanceof PluginReceiver
                ? ((PluginReceiver) receiver).isPluginOrderedBroadcast() : receiver.isOrderedBroadcast();
    }

    public static void setResult(BroadcastReceiver receiver, int code, String data, Bundle extras) {
        if (receiver instanceof PluginReceiver) ((PluginReceiver) receiver).setPluginResult(code, data, extras);
        else receiver.setResult(code, data, extras);
    }

    public static void setResultCode(BroadcastReceiver receiver, int code) {
        if (receiver instanceof PluginReceiver) ((PluginReceiver) receiver).setPluginResultCode(code);
        else receiver.setResultCode(code);
    }

    public static void setResultData(BroadcastReceiver receiver, String data) {
        if (receiver instanceof PluginReceiver) ((PluginReceiver) receiver).setPluginResultData(data);
        else receiver.setResultData(data);
    }

    public static void setResultExtras(BroadcastReceiver receiver, Bundle extras) {
        if (receiver instanceof PluginReceiver) ((PluginReceiver) receiver).setPluginResultExtras(extras);
        else receiver.setResultExtras(extras);
    }
}
